package xyz.zcraft.ostella.network.controller;

import com.google.gson.JsonObject;
import io.javalin.http.Context;
import org.jetbrains.annotations.NotNull;
import org.jspecify.annotations.NonNull;
import xyz.zcraft.ostella.api.OsuApi;
import xyz.zcraft.ostella.api.PerfPlusApi;
import xyz.zcraft.ostella.data.beatmap.BeatmapAnalysisData;
import xyz.zcraft.ostella.data.beatmap.BeatmapData;
import xyz.zcraft.ostella.data.score.ScoreType;
import xyz.zcraft.ostella.exception.ApiException;
import xyz.zcraft.ostella.network.*;
import xyz.zcraft.ostella.service.AsyncService;
import xyz.zcraft.ostella.service.CacheService;
import xyz.zcraft.ostella.service.RenderService;
import xyz.zcraft.ostella.util.TokenManager;
import xyz.zcraft.osu.model.BeatmapExtended;
import xyz.zcraft.osu.model.Beatmapset;
import xyz.zcraft.osu.model.ModSettings;
import xyz.zcraft.osu.model.Score;
import xyz.zcraft.osu.parser.BeatmapAnalyzer;
import xyz.zcraft.osu.parser.BeatmapParser;
import xyz.zcraft.osu.parser.BeatmapPatternAnalyzer;
import xyz.zcraft.osu.parser.data.beatmap.BeatmapPatternAnalysis;
import xyz.zcraft.osu.parser.data.beatmap.BeatmapSpecs;
import xyz.zcraft.osu.parser.data.beatmap.OsuBeatmap;
import xyz.zcraft.osu.parser.data.beatmap.WindowDifficulty;
import xyz.zcraft.osu.parser.exception.AnalyzeException;
import xyz.zcraft.osu.parser.exception.ParseException;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

import static xyz.zcraft.ostella.service.CacheService.tryCache;
import static xyz.zcraft.ostella.util.RequestUtil.*;

public class BeatmapController {
    final RenderService renderer;
    final AsyncService executor;
    final TokenManager tokenManager;
    final Router router;
    final PerfPlusApi perfPlusApi;

    public BeatmapController(Router router) {
        this.router = router;
        this.renderer = router.renderer;
        this.tokenManager = router.tokenManager;
        this.executor = router.executor;
        this.perfPlusApi = new PerfPlusApi(router.conf.performancePlus().endpoint());
    }

    static BeatmapExtended selectBeatmap(Beatmapset beatmapset, Long beatmapId) {
        if (beatmapset == null)
            throw new ApiException(ErrorCode.NO_BEATMAPSET_FOUND, "No beatmapset found");
        BeatmapExtended beatmap = beatmapset.getBeatmaps().stream()
                .filter(candidate -> Objects.equals(candidate.getId(), beatmapId))
                .findFirst()
                .orElseThrow(() -> new ApiException(ErrorCode.NO_BEATMAP_FOUND, "No beatmap found"));
        return BeatmapData.withBeatmapset(beatmap, beatmapset);
    }

    public void lookupBeatmap(@NotNull Context context) {
        if (context.queryParam("of") != null) {
            lookupBeatmapOfRefAsync(context);
        } else if (context.queryParam("ms") != null) {
            lookupBeatmapOfSetAsync(context);
        } else {
            lookupBeatmapOfIdAsync(context);
        }
    }

    private void lookupBeatmapOfSetAsync(@NotNull Context context) {
        final long ms = requireLong(context, "ms");
        final int i = requirePositiveInt(context, "i");

        context.future(() -> executor
                .enqueueAsync(() -> OsuApi.getBeatmapset(tokenManager.getTokenData(), ms))
                .thenApply(beatmapset -> {
                    if (beatmapset == null)
                        throw new ApiException(ErrorCode.NO_BEATMAPSET_FOUND, "No beatmapset found");

                    tryCache(beatmapset);

                    final List<BeatmapExtended> beatmaps = beatmapset.getBeatmaps();
                    if (beatmaps == null || i > beatmaps.size())
                        throw new ApiException(ErrorCode.NO_BEATMAP_FOUND, "Beatmap index out of range");
                    beatmaps.sort(Comparator.comparingDouble(BeatmapExtended::getDifficultyRating));
                    BeatmapExtended beatmapExtended = beatmaps.get(i - 1);
                    beatmapExtended = BeatmapData.withBeatmapset(beatmapExtended, beatmapset);
                    return beatmapExtended;
                })
                .thenAccept(beatmapExtended -> context.status(200).result(
                        new Response(true, "Success", beatmapLookupData(beatmapExtended)).toString()
                )));
    }

    private void lookupBeatmapOfRefAsync(@NotNull Context context) {
        final String of = requireStringFrom(context, "of", "rs", "bp", "mp", "rp");

        if ("mp".equals(of)) {
            lookupBeatmapFromSomeRoom(context);
        } else {
            lookupBeatmapFromSomeScore(context, of);
        }
    }

    private void lookupBeatmapFromSomeRoom(@NotNull Context context) {
        final String auth = context.header(Headers.OSU_AUTHORIZATION);

        Long roomId = MultiplayerLookup.roomId(context.queryParam("room"));

        if (roomId == null && auth == null) {
            throw new ApiException(ErrorCode.UNAUTHORIZED);
        }

        context.future(() -> executor
                .enqueueAsync(() -> roomId == null ? OsuApi.getCurrentRoom(auth)
                        : OsuApi.getRoom(tokenManager.getTokenData(), roomId))
                .thenApply(MultiplayerLookup::currentItem)
                .thenCompose(item -> item.getBeatmap() != null
                        ? java.util.concurrent.CompletableFuture.completedFuture(item.getBeatmap())
                        : executor.enqueueAsync(() -> OsuApi.getBeatmap(tokenManager.getTokenData(), item.getBeatmapId())))
                .thenApply(beatmap -> {
                    if (beatmap == null) throw new ApiException(ErrorCode.NO_BEATMAP_FOUND);
                    return beatmap;
                })
                .thenAccept(beatmap -> context.status(200).result(
                        new Response(true, "Success", beatmapLookupData(beatmap)).toString()
                )));
    }

    private void lookupBeatmapFromSomeScore(@NonNull Context context, @NotNull String of) {
        final int i = requirePositiveInt(context, "i");
        final long u = requireLong(context, "u");

        final ScoreType type = switch (of.toLowerCase()) {
            case "rs" -> ScoreType.RECENT;
            case "rp" -> ScoreType.RECENT_PASS;
            case "bp" -> ScoreType.BEST;
            default -> throw new ApiException(ErrorCode.ILLEGAL_ARGUMENT, "Invalid score type: " + of);
        };

        context.future(() -> executor.enqueueAsync(() -> OsuApi.getUserScores(tokenManager.getTokenData(), u, type, i))
                .thenCompose(scores -> {
                    if (scores == null || scores.size() < i)
                        throw new ApiException(ErrorCode.NO_SCORE_FOUND, "No scores found");

                    final Score score = scores.get(i - 1);

                    final var beatmapId = score.getBeatmap().getId();
                    final var beatmapsetId = score.getBeatmapset().getId();

                    context.header("X-Beatmap-Id", String.valueOf(beatmapId));
                    context.header("X-Beatmapset-Id", String.valueOf(beatmapsetId));

                    return executor
                            .enqueueAsync(() -> OsuApi.getBeatmapset(tokenManager.getTokenData(), beatmapsetId))
                            .thenApply(beatmapset -> {
                                if (beatmapset != null) tryCache(beatmapset);
                                return selectBeatmap(beatmapset, beatmapId);
                            });
                })
                .thenAccept(beatmap -> context.status(200).result(
                        new Response(true, "Success", beatmapLookupData(beatmap)).toString()
                )));
    }

    private JsonObject beatmapLookupData(BeatmapExtended beatmap) {
        final JsonObject data = new JsonObject();
        data.addProperty("beatmap_id", beatmap.getId());
        data.addProperty("beatmapset_id", beatmap.getBeatmapsetId());
        return data;
    }

    private void lookupBeatmapOfIdAsync(@NotNull Context context) {
        final long m = requireLong(context, "m");

        context.future(() -> loadBeatmap(m)
                .thenAccept(beatmapExtended -> context.status(200).result(
                        new Response(true, "Success", beatmapLookupData(beatmapExtended)).toString()
                )));
    }

    public void getBeatmapById(@NotNull Context context) {
        final String mod = optionalString(context, "mod");
        final long m = requirePathLong(context, "beatmapId");

        context.future(() -> loadBeatmap(m)
                .thenApply(beatmapExtended -> {
                    context.header("X-Beatmap-Id", String.valueOf(beatmapExtended.getId()));
                    context.header("X-Beatmapset-Id", String.valueOf(beatmapExtended.getBeatmapsetId()));

                    return beatmapExtended;
                })
                .thenCompose(beatmap -> ImageResponse.respond(context, beatmap,
                        data -> renderBeatmap(data, mod), renderer.getRenderExecutor())));
    }

    private CompletableFuture<BeatmapExtended> loadBeatmap(long beatmapId) {
        return executor.enqueueAsync(() -> OsuApi.getBeatmapsetFromBeatmap(tokenManager.getTokenData(), beatmapId))
                .thenApply(beatmapset -> {
                    // Preserve caching before selection, including the missing-map case.
                    if (beatmapset != null) tryCache(beatmapset);
                    return selectBeatmap(beatmapset, beatmapId);
                });
    }

    private byte[] renderBeatmap(BeatmapExtended beatmap, String mod) {
        try {
            final Path beatmapPath = CacheService.getBeatmapPath(beatmap.getId());
            final OsuBeatmap osuBeatmap = BeatmapParser.parseBeatmap(beatmapPath);
            var specs = BeatmapAnalyzer.calculateProperties(osuBeatmap, mod);

            final List<Double> diff = BeatmapAnalyzer.getWindowDifficulties(
                            osuBeatmap,
                            Duration.ofSeconds((long) Math.max(3, (beatmap.getTotalLength() / 50.0))),
                            specs.mods()
                    )
                    .stream()
                    .map(WindowDifficulty::pp)
                    .map(pp -> pp * pp)
                    .toList();

            return renderer.renderBeatmap(beatmap, specs, diff);
        } catch (Exception e) {
            throw new ApiException(ErrorCode.BEATMAP_PARSE_FAILED, e);
        }
    }

    public void getBeatmapAnalysisById(@NotNull Context context) {
        final long beatmapId = requirePathLong(context, "beatmapId");
        final String requestedMods = optionalString(context, "mod");
        final String normalizedMods;
        try {
            normalizedMods = ModSettings.format(ModSettings.parse(requestedMods));
        } catch (IllegalArgumentException e) {
            throw new ApiException(ErrorCode.ILLEGAL_ARGUMENT, e.getMessage(), e);
        }
        if (!perfPlusApi.isConfigured()) {
            throw new ApiException(ErrorCode.PERFORMANCE_PLUS_UNAVAILABLE,
                    "performancePlus.endpoint is not configured");
        }

        context.future(() -> executor
                .enqueueAsync(() -> OsuApi.getBeatmapsetFromBeatmap(tokenManager.getTokenData(), beatmapId))
                .thenApply(beatmapset -> {
                    BeatmapExtended beatmap = selectBeatmap(beatmapset, beatmapId);
                    context.header("X-Beatmap-Id", String.valueOf(beatmap.getId()));
                    context.header("X-Beatmapset-Id", String.valueOf(beatmap.getBeatmapsetId()));
                    return beatmap;
                })
                .thenCompose(beatmap -> {
                    final BeatmapSpecs diffSpec;
                    final BeatmapPatternAnalysis patterns;
                    try {
                        OsuBeatmap parsed = BeatmapParser.parseBeatmap(
                                CacheService.getBeatmapPath(beatmap.getId()));
                        diffSpec = BeatmapAnalyzer.calculateProperties(parsed, normalizedMods);
                        patterns = BeatmapPatternAnalyzer.analyze(parsed, diffSpec.attributes());
                    } catch (ParseException e) {
                        throw new ApiException(ErrorCode.BEATMAP_PARSE_FAILED, e);
                    } catch (AnalyzeException e) {
                        throw new ApiException(ErrorCode.SCORE_PARSE_FAILED, e);
                    }

                    return perfPlusApi.calculateBeatmap(beatmapId, normalizedMods)
                            .thenApply(performance -> {
                                if (performance == null) {
                                    throw new ApiException(ErrorCode.PERFORMANCE_PLUS_UNAVAILABLE,
                                            "performance+ is not configured");
                                }
                                return new BeatmapAnalysisData(
                                        beatmap,
                                        diffSpec,
                                        diffSpec.mods().stream().map(ModSettings::format).toList(),
                                        performance,
                                        patterns);
                            })
                            .exceptionally(error -> {
                                if (error.getCause() instanceof ApiException apiException) {
                                    throw apiException;
                                }
                                Exception wrapped = error instanceof Exception exception
                                        ? exception
                                        : new RuntimeException(error);
                                throw new ApiException(ErrorCode.PERFORMANCE_PLUS_UNAVAILABLE,
                                        "Failed to calculate performance+ for beatmap " + beatmapId,
                                        wrapped);
                            });
                })
                .thenCompose(data -> ImageResponse.respond(context, data, renderer::renderBeatmapAnalysis, renderer.getRenderExecutor())));
    }

    public void getBackground(@NotNull Context context) {
        final long m = requirePathLong(context, "beatmapId");

        context.future(() ->
                executor.enqueueAsync(() -> CacheService.getBeatmapPath(m))
                        .thenApply(p -> {
                            try {
                                return BeatmapParser.parseBeatmap(p);
                            } catch (ParseException e) {
                                throw new ApiException(ErrorCode.BEATMAP_PARSE_FAILED, e);
                            }
                        })
                        .thenApply(b -> {
                            final OsuBeatmap.Event.BackgroundEvent bg = (OsuBeatmap.Event.BackgroundEvent) b.getBgAndVideoEvents().stream().filter(e -> e.getType() == OsuBeatmap.Event.Type.BACKGROUND)
                                    .findFirst()
                                    .orElseThrow(() -> new ApiException(ErrorCode.NO_BACKGROUND_FOUND, "No background found"));

                            context.header("X-Beatmap-Id", String.valueOf(b.getBeatmapId()));
                            context.header("X-Beatmapset-Id", String.valueOf(b.getBeatmapSetId()));

                            String fileName = bg.getFileName();
                            if (fileName.startsWith("\"") && fileName.endsWith("\"")) {
                                fileName = fileName.substring(1, fileName.length() - 1);
                            }

                            return new BackgroundData(b.getBeatmapId(), b.getBeatmapSetId(), fileName);
                        })
                        .thenAccept(background -> {
                            if (ImageResponse.wantsJson(context)) {
                                putResult(context, background);
                                return;
                            }
                            CacheService.cacheBeatmapsetFile(background.beatmapsetId());
                            byte[] bytes = CacheService.extractFile(background.beatmapsetId(), background.fileName())
                                    .orElseThrow(() -> new ApiException(ErrorCode.NO_BACKGROUND_FOUND, "No background found"));
                            String contentType = java.net.URLConnection.guessContentTypeFromName(background.fileName());
                            context.status(200).contentType(contentType == null ? "application/octet-stream" : contentType).result(bytes);
                        })
        );
    }

    private record BackgroundData(long beatmapId, long beatmapsetId, String fileName) {
    }
}
