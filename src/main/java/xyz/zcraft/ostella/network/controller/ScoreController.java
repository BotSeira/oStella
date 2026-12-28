package xyz.zcraft.ostella.network.controller;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.annotations.SerializedName;
import io.javalin.http.Context;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jetbrains.annotations.NotNull;
import xyz.zcraft.ostella.api.OsuApi;
import xyz.zcraft.ostella.data.score.*;
import xyz.zcraft.ostella.db.ScoreStore;
import xyz.zcraft.ostella.exception.ApiException;
import xyz.zcraft.ostella.network.ErrorCode;
import xyz.zcraft.ostella.network.ImageResponse;
import xyz.zcraft.ostella.network.Response;
import xyz.zcraft.ostella.network.Router;
import xyz.zcraft.ostella.service.AsyncService;
import xyz.zcraft.ostella.service.CacheService;
import xyz.zcraft.ostella.service.PpCalculatorService;
import xyz.zcraft.ostella.service.RenderService;
import xyz.zcraft.ostella.util.RequestUtil;
import xyz.zcraft.ostella.util.Scores;
import xyz.zcraft.ostella.util.TokenManager;
import xyz.zcraft.ostella.util.WeightedRandom;
import xyz.zcraft.osu.model.*;
import xyz.zcraft.osu.parser.BeatmapAnalyzer;
import xyz.zcraft.osu.parser.BeatmapParser;
import xyz.zcraft.osu.parser.BeatmapPatternAnalyzer;
import xyz.zcraft.osu.parser.OsuParser;
import xyz.zcraft.osu.parser.data.MapConditions;
import xyz.zcraft.osu.parser.data.PerformanceAttributes;
import xyz.zcraft.osu.parser.data.beatmap.*;
import xyz.zcraft.osu.parser.exception.AnalyzeException;
import xyz.zcraft.osu.parser.exception.ParseException;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

import static xyz.zcraft.ostella.service.CacheService.tryCache;
import static xyz.zcraft.ostella.service.CacheService.tryDeleteCachePath;
import static xyz.zcraft.ostella.util.RequestUtil.*;

public class ScoreController {
    private static final Logger LOG = LogManager.getLogger(ScoreController.class);
    private static final Gson GSON = new Gson();
    private static final Map<BeatmapPatternAnalysis.PatternType, Integer> PATTERN_WEIGHTS = Map.of(
            BeatmapPatternAnalysis.PatternType.TECH, 600,
            BeatmapPatternAnalysis.PatternType.READING, 500,
            BeatmapPatternAnalysis.PatternType.FLOW, 400,
            BeatmapPatternAnalysis.PatternType.STREAM, 300,
            BeatmapPatternAnalysis.PatternType.ALT, 300,
            BeatmapPatternAnalysis.PatternType.AIM, 10
    );
    public final RenderService renderer;
    public final AsyncService executor;
    public final TokenManager tokenManager;
    public final Router router;

    public ScoreController(Router router) {
        this.router = router;
        this.renderer = router.renderer;
        this.executor = router.executor;
        this.tokenManager = router.tokenManager;
    }

    static int scoreLookupFetchLimit(int index, List<ScoreFilter> filters) {
        return filters.isEmpty() ? index : OsuApi.MAX_USER_SCORES_LIMIT;
    }

    private static JsonObject mapScoreToJson(TargetScore targetScore) {
        final OsuBeatmap osuBeatmap;
        final BeatmapSpecs diffSpec;

        final ScoreEntry entry = targetScore.entry();
        final Score score = entry.getScore();
        final UserExtended user = targetScore.user();

        try {
            osuBeatmap = BeatmapParser.parseBeatmap(CacheService.getBeatmapPath(score.getBeatmapId()));
            diffSpec = BeatmapAnalyzer.calculateProperties(osuBeatmap, score.getMods());
        } catch (Exception e) {
            throw new ApiException(ErrorCode.BEATMAP_PARSE_FAILED, e);
        }

        JsonObject result = new JsonObject();
        result.add("user", GSON.toJsonTree(user));
        result.add("score", GSON.toJsonTree(score));
        result.addProperty("diff", "%.2f★ (CS %.2f / AR %.2f / OD %.2f / HP %.2f)".formatted(
                diffSpec.difficulty().starRating(),
                diffSpec.attributes().cs(),
                diffSpec.attributes().ar(),
                diffSpec.attributes().od(),
                diffSpec.attributes().hp()
        ));
        result.addProperty("best_index", entry.getBestIndex());
        result.addProperty("pp_weight", score.getWeight() == null ? 0.0 : score.getWeight().getPercentage());
        return result;
    }

    private static double getArFactor(double ar) {
        if (ar >= 8.25) {
            return 0.0;
        }

        return 2.5 * (1.0 - Math.exp(-1.3 * (8.25 - ar)));
    }

    private static double getCsFactor(double cs) {
        if (cs <= 8.0) {
            return 0.0;
        }

        return Math.pow((cs - 8.0) / 4.0, 1.25);
    }

    private List<Score> applyFilters(List<Score> scores, List<ScoreFilter> filters) {
        if (filters.isEmpty()) {
            return scores;
        }
        return scores.stream()
                .filter(score -> filters.stream().allMatch(filter -> filter.matches(score, () -> {
                    final Long id = score.getBeatmapset().getId();
                    final var beatmapset = executor.enqueueAsync(() -> OsuApi.getBeatmapset(tokenManager.getTokenData(), id)).join();
                    tryCache(beatmapset);
                    return beatmapset;
                }, null)))
                .toList();
    }

    public void lookupScore(@NotNull Context context) {
        if (context.queryParam("of") != null) {
            lookupScoreOfRefAsync(context);
        } else if (context.queryParam("m") != null) {
            lookupScoreOfBeatmapAsync(context);
        } else if (context.queryParam("ms") != null) {
            lookupScoreOfBeatmapsetAsync(context);
        } else {
            lookupScoreOfIdAsync(context);
        }
    }

    public void getScoreById(@NotNull Context context) {
        final long scoreId = requirePathScoreId(context, "scoreId");
        context.future(() -> loadScore(context, scoreId, true)
                .thenCompose(score -> ImageResponse.respond(context, score, this::renderScore, renderer.getRenderExecutor())));
    }

    private CompletableFuture<Score> loadScore(Context context, long scoreId, boolean requireExtendedUser) {
        return router.getScore(scoreId)
                .thenApply(score -> {
                    if (score == null) throw new ApiException(ErrorCode.NO_SCORE_FOUND);
                    context.header("X-Beatmap-Id", String.valueOf(Scores.getBeatmapId(score)))
                            .header("X-Score-Id", ScoreId.format(score));
                    return score;
                })
                .thenCompose(score -> {
                    if (score.getUser() != null && (!requireExtendedUser || score.getUser() instanceof UserExtended))
                        return CompletableFuture.completedFuture(score);
                    return executor.enqueueAsync(() -> OsuApi.getUser(tokenManager.getTokenData(), score.getUserId()))
                            .thenApply(user -> {
                                score.setUser(user);
                                return score;
                            });
                })
                .thenCompose(score -> {
                    final Optional<BeatmapExtended> beatmapJsonCache = CacheService.getBeatmapJsonCache(score.getBeatmapId());
                    if (beatmapJsonCache.isPresent()) {
                        score.setBeatmap(beatmapJsonCache.get());
                        return CompletableFuture.completedFuture(score);
                    }
                    return executor.enqueueAsync(() -> OsuApi.getBeatmap(tokenManager.getTokenData(), score.getBeatmapId()))
                            .thenApply(beatmap -> {
                                score.setBeatmap(beatmap);
                                CacheService.tryCache(beatmap);
                                return score;
                            });
                })
                .thenCompose(score -> {
                    final Optional<Beatmapset> beatmapsetJsonCache = CacheService.getBeatmapsetJsonCache(score.getBeatmap().getBeatmapsetId());
                    if (beatmapsetJsonCache.isPresent()) {
                        score.setBeatmapset(beatmapsetJsonCache.get());
                        return CompletableFuture.completedFuture(score);
                    }
                    return executor.enqueueAsync(() -> OsuApi.getBeatmapset(tokenManager.getTokenData(), score.getBeatmap().getBeatmapsetId()))
                            .thenApply(beatmapset -> {
                                score.setBeatmapset(beatmapset);
                                tryCache(beatmapset);
                                return score;
                            });
                });
    }

    public void getReworkedScore(@NotNull Context context) {
        final long scoreId = requirePathScoreId(context, "scoreId");
        var calculators = router.calculators(context);

        context.future(() -> loadScore(context, scoreId, false).thenCompose(score -> {
            // simulate osu infers the 300 count from the entire map.
            if ((score.getRulesetId() != null && score.getRulesetId() != 0) || Boolean.FALSE.equals(score.getPassed())) {
                throw new ApiException(ErrorCode.ILLEGAL_ARGUMENT, "Only passed osu!standard scores can be simulated");
            }
            return executor.enqueueAsync(() -> CacheService.getBeatmapPath(Scores.getBeatmapId(score)))
                    .thenCompose(path -> recalculate(context, score, path, calculators));
        }));
    }

    private CompletableFuture<Void> recalculate(Context context, Score score, Path path, Router.Calculators calculators) {
        final OsuBeatmap beatmap;
        final CompletableFuture<Attributes> current;
        try {
            beatmap = BeatmapParser.parseBeatmap(path);
            current = calculators.base() == null
                    ? CompletableFuture.completedFuture(new Attributes(OsuParser.getBeatmapDiffAttr(beatmap, score.getMods()),
                    OsuParser.getScorePerfAttr(score, beatmap)))
                    : calculateScore(score, path, calculators.base());
        } catch (ParseException e) {
            throw new ApiException(ErrorCode.BEATMAP_PARSE_FAILED, e);
        } catch (AnalyzeException e) {
            throw new ApiException(ErrorCode.CALCULATION_FAILED, e);
        }

        return current.thenCombine(calculateScore(score, path, calculators.target()),
                        (base, target) -> new ScoreComparison(score, calculators.label(),
                                calculators.target().getDescription(), base, target))
                .thenCompose(data -> ImageResponse.respond(context, data, comparison -> {
                    try {
                        return renderer.renderReworkedScore(comparison, BeatmapAnalyzer.calculateProperties(beatmap, score.getMods()));
                    } catch (AnalyzeException e) {
                        throw new ApiException(ErrorCode.CALCULATION_FAILED, e);
                    }
                }, renderer.getRenderExecutor()));
    }

    private CompletableFuture<Attributes> calculateScore(Score score, Path path, PpCalculatorService calculator) {
        final long tickMisses = score.getStatistics().getOrDefault("large_tick_miss",
                score.getMaximumStatistics() == null ? 0L : Scores.getSliderTickMax(score) - Scores.getSliderTick(score));
        final long tailMisses = score.getStatistics().getOrDefault("slider_tail_miss",
                score.getMaximumStatistics() == null ? 0L : Scores.getSliderEndMax(score) - Scores.getSliderEnd(score));
        return calculator.enqueueScoreCalculation(path, score.getMods(), Math.toIntExact(score.getMaxCombo()),
                        Math.toIntExact(Scores.getOkCount(score)), Math.toIntExact(Scores.getMehCount(score)),
                        Math.toIntExact(Scores.getMissCount(score)), score.getAccuracy(),
                        Math.toIntExact(Math.max(0, tickMisses)), Math.toIntExact(Math.max(0, tailMisses)))
                .handle((result, error) -> {
                    if (error != null) {
                        LOG.error("Failed to recalculate score {} with {}", score.getId(), calculator.getName(), error);
                        throw new ApiException(ErrorCode.CALCULATION_FAILED);
                    }
                    return new Attributes(result.difficultyAttributes(), result.performanceAttributes());
                });
    }

    private byte[] renderScore(Score score) {
        try {
            final OsuBeatmap osuBeatmap = BeatmapParser.parseBeatmap(CacheService.getBeatmapPath(Scores.getBeatmapId(score)));
            final BeatmapSpecs diffSpec = BeatmapAnalyzer.calculateProperties(osuBeatmap, score.getMods());

            Double calPp = null;
            Double ppFc = null;
            try {
                calPp = OsuParser.estimatePp(score, osuBeatmap);
                ppFc = OsuParser.getScoreAttributes(
                        osuBeatmap,
                        MapConditions.builder()
                                .mods(ModSettings.format(score.getMods()))
                                .accuracy(score.getAccuracy())
                                .fc(true)
                                .build()
                ).performance().pp();
            } catch (AnalyzeException e) {
                LOG.error("Failed to estimate pp for score id: {}", score.getId(), e);
            }

            if (score.getPp() == null) {
                score.setPp(calPp);
            }

            CacheService.tryCache(score);

            final boolean replayPresent = (score.getHasReplay() != null && score.getHasReplay()) || CacheService.hasReplayCache(score.getId());

            return renderer.renderScore(score, diffSpec, calPp, replayPresent, ppFc);
        } catch (ParseException e) {
            throw new ApiException(ErrorCode.BEATMAP_PARSE_FAILED, e);
        } catch (AnalyzeException e) {
            throw new ApiException(ErrorCode.SCORE_PARSE_FAILED, e);
        }
    }

    private void lookupScoreOfIdAsync(@NotNull Context context) {
        final long scoreId = requireScoreId(context, "s");
        context.future(() -> router.getScore(scoreId)
                .thenAccept(score -> context.status(200).result(
                        new Response(true, "Success", scoreLookupData(score)).toString()
                )));
    }

    private void lookupScoreOfBeatmapAsync(@NotNull Context context) {
        final long m = requireLong(context, "m");
        final long u = requireLong(context, "u");
        final String mod = optionalString(context, "mod");

        context.future(() -> executor.enqueueAsync(() -> OsuApi.getUserBeatmapScore(tokenManager.getTokenData(), u, m, mod))
                .thenCompose(onlineScore -> {
                            final List<ScoreRecord> stored = ScoreStore.getScoresForUsers(m, List.of(u), ScoreStore.SortType.PP);
                            if (onlineScore == null && stored.isEmpty()) {
                                throw new ApiException(ErrorCode.NO_SCORE_FOUND);
                            }

                            if (onlineScore != null) {
                                stored.add(ScoreRecord.fromScore(onlineScore));
                            }

                            final ScoreRecord scoreRecord = stored.stream()
                                    .max(Comparator.comparing(ScoreRecord::pp, Comparator.nullsFirst(Comparator.naturalOrder())))
                                    .orElseThrow(() -> new ApiException(ErrorCode.NO_SCORE_FOUND));

                            return router.getScore(scoreRecord.scoreId())
                                    .thenApply(score -> {
                                        context.header("X-Score-Id", String.valueOf(score.getId()));
                                        router.enrichScoreFields(List.of(score), false);
                                        return score;
                                    });
                        }
                )
                .thenAccept(score -> context.status(200).result(
                        new Response(true, "Success", scoreLookupData(score)).toString()
                )));
    }

    private void lookupScoreOfRefAsync(@NotNull Context context) {
        context.future(() -> getScoreFromRefAsync(context)
                .thenApply(Score::getId)
                .thenCompose(router::getScore)
                .thenAccept(score -> context.status(200).result(
                        new Response(true, "Success", scoreLookupData(score)).toString()
                )));
    }

    private JsonObject scoreLookupData(Score score) {
        if (score == null) throw new ApiException(ErrorCode.NO_SCORE_FOUND);

        final JsonObject data = new JsonObject();
        if (ScoreId.isLocal(score)) {
            data.addProperty("score_id", ScoreId.format(score));
        } else {
            data.addProperty("score_id", score.getId());
        }

        if (score.getBeatmap() != null) {
            data.addProperty("beatmap_id", score.getBeatmap().getId());
            data.addProperty("beatmapset_id", score.getBeatmap().getBeatmapsetId());
        }

        if (score.getBeatmapset() != null) {
            data.addProperty("beatmapset_id", score.getBeatmapset().getId());
        }

        return data;
    }

    public CompletableFuture<Score> getScoreFromBeatmapsetAsync(@NotNull Context context) {
        final long ms = requireLong(context, "ms");
        final int i = requirePositiveInt(context, "i");
        final long u = requireLong(context, "u");
        final String mod = optionalString(context, "mod");

        return executor.enqueueAsync(() -> OsuApi.getBeatmapset(tokenManager.getTokenData(), ms))
                .thenCompose(beatmapset -> {
                    if (beatmapset == null) throw new ApiException(ErrorCode.NO_BEATMAPSET_FOUND);

                    final List<BeatmapExtended> beatmaps = beatmapset.getBeatmaps();

                    if (beatmaps.size() < i) throw new ApiException(ErrorCode.NO_BEATMAP_FOUND);

                    beatmaps.sort(Comparator.comparingDouble(BeatmapExtended::getDifficultyRating));
                    final BeatmapExtended beatmap = beatmaps.get(i - 1);
                    beatmap.setBeatmapset(beatmapset);
                    context.header("X-Beatmap-Id", String.valueOf(beatmap.getId()));
                    return executor.enqueueAsync(() -> OsuApi.getUserBeatmapScore(tokenManager.getTokenData(), u, beatmap.getId(), mod))
                            .thenCompose(onlineScore -> {
                                final List<ScoreRecord> stored = ScoreStore.getScoresForUsers(beatmap.getId(), List.of(u), ScoreStore.SortType.PP);
                                if (onlineScore == null && stored.isEmpty()) {
                                    throw new ApiException(ErrorCode.NO_SCORE_FOUND);
                                }

                                if (onlineScore != null) {
                                    stored.add(ScoreRecord.fromScore(onlineScore));
                                }

                                final ScoreRecord scoreRecord = stored.stream()
                                        .max(Comparator.comparing(ScoreRecord::pp, Comparator.nullsFirst(Comparator.naturalOrder())))
                                        .orElseThrow(() -> new ApiException(ErrorCode.NO_SCORE_FOUND));

                                return router.getScore(scoreRecord.scoreId())
                                        .thenApply(score -> {
                                            score.setBeatmap(beatmap);
                                            score.setBeatmapset(beatmapset);
                                            return score;
                                        });
                            });
                });

    }

    private void lookupScoreOfBeatmapsetAsync(@NotNull Context context) {
        context.future(() -> getScoreFromBeatmapsetAsync(context)
                .thenAccept(score -> context.status(200).result(
                        new Response(true, "Success", scoreLookupData(score)).toString()
                )));
    }

    public CompletableFuture<Score> getScoreFromRefAsync(@NotNull Context context) {
        final String of = requireStringFrom(context, "of", "rs", "bp", "rp", "bd");
        final long u = requireLong(context, "u");
        final int i = requirePositiveInt(context, "i");
        final List<ScoreFilter> filters = requireScoreFilters(context, router::getReplayBlocking);

        final ScoreType type = switch (of.toLowerCase()) {
            case "rs" -> ScoreType.RECENT;
            case "rp" -> ScoreType.RECENT_PASS;
            case "bp", "bd" -> ScoreType.BEST;
            default -> throw new ApiException(ErrorCode.ILLEGAL_ARGUMENT, "Invalid score type: " + of);
        };
        final int fetchLimit = scoreLookupFetchLimit(i, filters);

        return executor
                .enqueueAsync(() -> OsuApi.getUserScores(tokenManager.getTokenData(), u, type, fetchLimit))
                .thenApply(result -> {
                    ScoreStore.upsertScores(result);
                    List<Score> scores = new ArrayList<>(result);
                    if ("bd".equalsIgnoreCase(of)) {
                        scores = ScoreStore.getUserBests(u, i)
                                .stream()
                                .map(ScoreRecord::toScore)
                                .map(router::fillBeatmaps)
                                .toList();
                    }

                    if (!filters.isEmpty()) {
                        scores.forEach(Router::ensurePp);
                    }

                    List<Score> filteredScores = applyFilters(scores, filters);
                    if (filteredScores.size() < i) {
                        throw new ApiException(ErrorCode.NO_SCORE_FOUND, "No scores found for user!");
                    }

                    return filteredScores.get(i - 1);
                });
    }

    public void randomScore(@NotNull Context context) {
        final long minRank = optionalLong(context, "min_rank", Long.MAX_VALUE);
        context.future(() ->
                executor.enqueueAsync(() -> OsuApi.getLatestPassedScores(tokenManager.getTokenData()))
                        .thenApply(scores -> {
                            WeightedRandom<Long> userIds = new WeightedRandom<>();

                            scores.stream()
                                    .map(Score::getUserId)
                                    .distinct()
                                    .forEach(l -> userIds.add(l, 1));

                            return userIds;
                        })
                        .thenCompose(userIds -> findAvailableScore(userIds, minRank, Map.of(), 40))
                        .thenApply(ScoreController::mapScoreToJson)
                        .thenAccept(result ->
                                context.status(200).result(new Response(true, "Success", result).toString())
                        )
        );
    }

    public void randomScoreFromUsers(@NotNull Context context) {
        final JsonObject body = JsonParser.parseString(context.body()).getAsJsonObject();

        final RandomScoreRequest randomScoreRequest = GSON.fromJson(body, RandomScoreRequest.class);

        if (randomScoreRequest.uids() == null || randomScoreRequest.uids().isEmpty()) {
            throw new ApiException(ErrorCode.ILLEGAL_ARGUMENT, "No users provided!");
        }

        WeightedRandom<Long> userIds = new WeightedRandom<>();

        for (Long uid : randomScoreRequest.uids()) {
            final double weight = Optional.ofNullable(randomScoreRequest.weightFactor())
                    .map(WeightFactor::users)
                    .map(m -> m.get(uid))
                    .orElse(1.0);

            if (weight < 0.0) {
                continue;
            }

            userIds.add(uid, weight);
        }

        final Map<Long, Double> scoreWeights = Optional.ofNullable(randomScoreRequest.weightFactor())
                .map(WeightFactor::scores)
                .orElse(Map.of());

        context.future(() ->
                findAvailableScore(userIds, Long.MAX_VALUE, scoreWeights, 200)
                        .thenApply(ScoreController::mapScoreToJson)
                        .thenAccept(result ->
                                context.status(200).result(new Response(true, "Success", result).toString())
                        )
        );
    }

    public void randomScoreFromUsersWeights(@NotNull Context context) {
        final long userId = requirePathLong(context, "userId");

        final boolean allWeights = optionalBoolean(context, "all", false);

        final JsonElement jsonElement = JsonParser.parseString(context.body());
        final Map<Long, Double> scoreWeights;

        if (jsonElement == null || !jsonElement.isJsonObject()) {
            scoreWeights = Map.of();
        } else {
            final JsonObject body = jsonElement.getAsJsonObject();

            final RandomScoreRequest randomScoreRequest = GSON.fromJson(body, RandomScoreRequest.class);

            scoreWeights = Optional.ofNullable(randomScoreRequest.weightFactor())
                    .map(WeightFactor::scores)
                    .orElse(Map.of());
        }
        context.future(() ->
                executor.enqueueAsync(() -> OsuApi.getUserScores(tokenManager.getTokenData(), userId, ScoreType.BEST, 200))
                        .thenApply(scores -> {
                            ScoreStore.upsertScores(scores);
                            List<ScoreEntry> candidates = new ArrayList<>(scores.size());
                            for (int i = 0; i < scores.size(); i++) {
                                final ScoreEntry e = new ScoreEntry(i + 1, scores.get(i));
                                e.setScoreType("Ranked");
                                candidates.add(e);
                            }

                            final List<Score> stored = ScoreStore.getUserBests(userId, 40).stream()
                                    .map(ScoreRecord::toScore)
                                    .sorted(Comparator.comparing(Score::getPp).reversed())
                                    .toList();

                            for (int i = 0; i < stored.size(); i++) {
                                final Score current = stored.get(i);
                                final boolean isUnranked = candidates.stream()
                                        .map(ScoreEntry::getScore)
                                        .map(Score::getId)
                                        .noneMatch(id -> id.equals(current.getId()));
                                if (isUnranked) {
                                    final ScoreEntry e = new ScoreEntry(i + 1, current);
                                    e.setScoreType("Unranked");
                                    candidates.add(e);
                                }
                            }

                            final Map<ScoreEntry, Double> weights = getWeights(candidates, scoreWeights);

                            if (weights.isEmpty()) {
                                return "No scores found!";
                            }

                            final double sum = weights.values().stream().mapToDouble(Double::doubleValue).sum();
                            double showed = 0;

                            StringBuilder sb = new StringBuilder();

                            final List<Map.Entry<ScoreEntry, Double>> list = weights.entrySet()
                                    .stream()
                                    .sorted((a, b) -> Double.compare(b.getValue(), a.getValue())).toList();

                            final int LIMIT = allWeights ? 1000 : 12;

                            for (int i = 0; i < Math.min(LIMIT, list.size()); i++) {
                                final Map.Entry<ScoreEntry, Double> e = list.get(i);
                                final double percentage = (e.getValue() / sum) * 100;
                                sb.append("__")
                                        .append(e.getKey().getScoreType().equalsIgnoreCase("Ranked") ? "BP" : "BD")
                                        .append("%03d".formatted(e.getKey().getBestIndex()))
                                        .append("__:")
                                        .append(String.format("%05.2f%%", percentage)).append("   ");
                                showed += percentage;
                            }

                            if (list.size() > LIMIT) {
                                sb.append("\n").append("... and %d more(%05.2f%%)".formatted(list.size() - LIMIT, 100 - showed));
                            }

                            return sb.toString().trim();
                        })
                        .thenAccept(result -> RequestUtil.putResult(context, result))

        );
    }

    private CompletableFuture<TargetScore> findAvailableScore(
            WeightedRandom<Long> userIds, long minRank, Map<Long, Double> weights, int maxLimit
    ) {
        if (userIds.isEmpty()) {
            return CompletableFuture.failedFuture(
                    new ApiException(ErrorCode.NO_SCORE_FOUND, "No available scores found!")
            );
        }

        long userId = userIds.getAndRemove();

        return executor
                .enqueueAsync(() ->
                        OsuApi.getUserScores(
                                tokenManager.getTokenData(),
                                userId,
                                ScoreType.BEST,
                                maxLimit
                        )
                )
                .thenApply(scores -> {
                    ScoreStore.upsertScores(scores);
                    List<ScoreEntry> candidates = new ArrayList<>(scores.size());
                    for (int i = 0; i < scores.size(); i++) {
                        final ScoreEntry e = new ScoreEntry(i + 1, scores.get(i));
                        e.setScoreType("Ranked");
                        candidates.add(e);
                    }
                    return candidates;
                }).thenApply(entries -> {
                    final List<Score> stored = ScoreStore.getUserBests(userId, 40).stream()
                            .map(ScoreRecord::toScore)
                            .sorted(Comparator.comparing(Score::getPp).reversed())
                            .toList();

                    for (int i = 0; i < stored.size(); i++) {
                        final Score current = stored.get(i);
                        final boolean isUnranked = entries.stream()
                                .map(ScoreEntry::getScore)
                                .map(Score::getId)
                                .noneMatch(id -> id.equals(current.getId()));
                        if (isUnranked) {
                            final ScoreEntry e = new ScoreEntry(i + 1, current);
                            e.setScoreType("Unranked");
                            entries.add(e);
                        }
                    }
                    return entries;
                }).thenCompose(scores -> {
                    List<ScoreEntry> candidates = scores.stream()
                            .filter(e -> Scores.replayPresent(e.getScore()))
                            .toList();

                    if (candidates.isEmpty()) {
                        return findAvailableScore(userIds, minRank, weights, maxLimit);
                    }

                    return executor.enqueueAsync(() -> OsuApi.getUser(tokenManager.getTokenData(), userId))
                            .thenCompose(user -> {
                                if (user == null
                                        || user.getStatistics() == null
                                        || user.getStatistics().getGlobalRank() == null
                                        || user.getStatistics().getGlobalRank() > minRank) {
                                    return findAvailableScore(userIds, minRank, weights, maxLimit);
                                }

                                WeightedRandom<ScoreEntry> randomScores = new WeightedRandom<>();

                                final Map<ScoreEntry, Double> finalWeights = getWeights(candidates, weights);

                                if (finalWeights.isEmpty()) {
                                    return findAvailableScore(userIds, minRank, weights, maxLimit);
                                }

                                for (Map.Entry<ScoreEntry, Double> entry : finalWeights.entrySet()) {
                                    randomScores.add(entry.getKey(), entry.getValue());
                                }

                                ScoreEntry selected = randomScores.next();

                                return CompletableFuture.completedFuture(new TargetScore(selected, user));
                            });
                });
    }

    private Map<ScoreEntry, Double> getWeights(List<ScoreEntry> candidates, Map<Long, Double> weights) {
        HashMap<ScoreEntry, Double> baseWeights = new HashMap<>();

        for (ScoreEntry current : candidates) {
            try {
                baseWeights.put(current, getWeight(current));
            } catch (ParseException e) {
                LOG.warn("Failed to parse beatmap with id {}", current.getScore().getBeatmapId(), e);
            }
        }

        if (baseWeights.isEmpty()) {
            return Map.of();
        }

        final double maxWeight = baseWeights.values()
                .stream()
                .max(Double::compareTo)
                .get();
        if (maxWeight <= 0) {
            return Map.of();
        }

        HashMap<ScoreEntry, Double> finalWeights = new HashMap<>();

        for (Map.Entry<ScoreEntry, Double> entry : baseWeights.entrySet()) {
            final double normalizedWeight = entry.getValue() / maxWeight;

            final double extraFactor = weights.getOrDefault(entry.getKey().getScore().getId(), 1.0);

            if (entry.getKey().getBestIndex() > 40 && normalizedWeight < 0.5) {
                if (extraFactor <= 1.0) {
                    continue;
                }
            }

            final double powWeight = Math.pow(normalizedWeight, 2.5);

            final double finalWeight = powWeight * extraFactor;

            if (finalWeight < 0.0) {
                continue;
            }

            finalWeights.put(entry.getKey(), finalWeight);
        }

        if (finalWeights.isEmpty()) {
            return Map.of();
        }

        // Extra normalization to make the result more human-friendly, maybe...
        final double maxFinalWeight = finalWeights.values()
                .stream()
                .max(Double::compareTo)
                .orElse(0.0);
        if (maxFinalWeight <= 0) {
            return Map.of();
        }

        for (var entry : finalWeights.entrySet()) {
            entry.setValue(entry.getValue() / maxFinalWeight);
        }

        return finalWeights;
    }

    private double getWeight(ScoreEntry entry) throws ParseException {
        final Long beatmapId = entry.getScore().getBeatmapId();
        final OsuBeatmap osuBeatmap = BeatmapParser.parseBeatmap(CacheService.getBeatmapPath(beatmapId));
        final BeatmapAttributes difficultyAttribute = BeatmapAnalyzer.calculateDifficulty(osuBeatmap, entry.getScore().getMods());
        final BeatmapPatternAnalysis patternAnalysis = BeatmapPatternAnalyzer.analyze(osuBeatmap, difficultyAttribute);

        double patternWeight = 0;

        for (BeatmapPatternAnalysis.PatternScore type : patternAnalysis.types()) {
            patternWeight += (PATTERN_WEIGHTS.getOrDefault(type.type(), 10) * type.percentage());
        }

        final double modWeightFactor = getModWeightFactor(entry);
        final double attributeFactor = getAttributeFactor(difficultyAttribute);
        final double bestIndexFactor = getBestIndexFactor(entry);

        final double factor = 1 + bestIndexFactor + modWeightFactor + attributeFactor;

        return (patternWeight * Math.max(0.1, factor));
    }

    private double getBestIndexFactor(ScoreEntry entry) {
        final int x = entry.getBestIndex();

        return Math.clamp((200.0 / (x + 40.0)) - 4.0, -2.5, 0.5);
    }

    private double getModWeightFactor(ScoreEntry entry) {
        final ModSet mods = new ModSet(entry.getScore().getMods().stream().map(Mod::getAcronym).filter(Objects::nonNull).collect(Collectors.toSet()));

        double factor = 1.0;

        if (mods.has("FL"))
            factor += 0.5;

        if (mods.has("EZ"))
            factor += 0.5;

        if (mods.has("HR"))
            factor += 0.4;

        if (mods.has("DT") || mods.has("NC"))
            factor -= 0.25;

        if (mods.has("HD"))
            factor *= 1.1;

        return factor;
    }

    private double getAttributeFactor(BeatmapAttributes difficultyAttribute) {
        double attributeFactor = 0.0;

        // Precision...
        attributeFactor += getCsFactor(difficultyAttribute.cs());

        // Reading!
        attributeFactor += getArFactor(difficultyAttribute.ar());

        return attributeFactor;
    }

    public void removeScoreById(@NotNull Context ctx) {
        final long scoreId = requirePathScoreId(ctx, "scoreId");
        final Long user = optionalLong(ctx, "user", null);

        final ScoreRecord storedScore = ScoreStore.getScore(scoreId);
        final Path scoreJsonCache = CacheService.existingCachePath("score", scoreId);
        final Path replayCache = CacheService.existingCachePath("replay", scoreId);

        if (storedScore == null && scoreJsonCache == null && replayCache == null) {
            throw new ApiException(ErrorCode.NO_SCORE_FOUND, "Score " + ScoreId.format(scoreId) + " not found");
        }

        if (user != null) {
            if (storedScore != null) {
                if (storedScore.userId() != user)
                    throw new ApiException(ErrorCode.NOT_SCORE_OWNER, "Score does not belong to the user");
            }

            try {
                CacheService.getScoreJsonCache(scoreId).ifPresent(s -> {
                    if (!Objects.equals(s.getUserId(), user)) {
                        throw new ApiException(ErrorCode.NOT_SCORE_OWNER, "Score does not belong to the user");
                    }
                });
            } catch (IOException e) {
                LOG.error("Failed to check score owner", e);
            }
        }

        JsonObject result = new JsonObject();
        if (storedScore != null) {
            result.addProperty("database", ScoreStore.deleteScore(scoreId, null) == 0 ? "failed" : "deleted");
        } else {
            result.addProperty("database", "absent");
        }

        if (scoreJsonCache != null) {
            result.addProperty("score", tryDeleteCachePath(scoreJsonCache) ? "deleted" : "failed");
        } else {
            result.addProperty("score", "absent");
        }

        if (replayCache != null) {
            result.addProperty("replay", tryDeleteCachePath(replayCache) ? "deleted" : "failed");
        } else {
            result.addProperty("replay", "absent");
        }

        putResult(ctx, result);
    }

    public record Attributes(DifficultyAttributes difficulty, PerformanceAttributes performance) {
    }

    public record ScoreComparison(Score score, String ppVersion, String ppDesc, Attributes current,
                                  Attributes reworked) {
    }

//    public void getReplayInfo(@NotNull Context ctx) {
//        final long scoreId = requirePathLong(ctx, "scoreId");
//
//        ctx.future(() -> executor.enqueueAsync(() -> OsuAPI.getScore(tokenManager.getTokenData(), scoreId))
//                .thenCompose(score -> {
//                    if (score.getHasReplay() == null || !score.getHasReplay()) {
//                        throw new ApiException(ErrorCode.REPLAY_UNAVAILABLE);
//                    }
//                    return router.replayController.getReplayFuture(score.getId())
//                            .thenApply(replayPath -> {
//                                try {
//                                    final OsuReplay osuReplay = ReplayParser.parseReplay(replayPath);
//                                    osuReplay.replayInfo()
//                                } catch (ParseException e) {
//                                    throw new ApiException(ErrorCode.REPLAY_PARSE_FAILED);
//                                }
//                            });
//                })
//        );
//    }

    private record ModSet(Set<String> acronyms) {
        public boolean has(Collection<String> acronyms) {
            return this.acronyms.containsAll(acronyms);
        }

        public boolean has(String acronyms) {
            if (acronyms.length() % 2 != 0) {
                throw new IllegalArgumentException("Invalid mod string: " + acronyms);
            }

            List<String> result = new ArrayList<>();

            for (int i = 0; i < acronyms.length(); i += 2) {
                result.add(acronyms.substring(i, i + 2));
            }

            return this.has(result);
        }
    }

    private record TargetScore(ScoreEntry entry, UserExtended user) {
    }

    private record RandomScoreRequest(
            List<Long> uids,
            @SerializedName("weight_factor") WeightFactor weightFactor
    ) {
    }

    private record WeightFactor(
            Map<Long, Double> scores,
            Map<Long, Double> users
    ) {
    }
}
