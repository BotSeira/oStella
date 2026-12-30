package xyz.zcraft.ostella.network.controller;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import desu.life.RosuFFI;
import io.javalin.http.Context;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jetbrains.annotations.NotNull;
import org.jspecify.annotations.NonNull;
import xyz.zcraft.ostella.api.PerfPlusApi;
import xyz.zcraft.ostella.data.PerformanceGraphData;
import xyz.zcraft.ostella.data.score.ScoreAnalysisData;
import xyz.zcraft.ostella.data.score.ScoreId;
import xyz.zcraft.ostella.exception.ApiException;
import xyz.zcraft.ostella.network.ErrorCode;
import xyz.zcraft.ostella.network.ImageResponse;
import xyz.zcraft.ostella.network.Response;
import xyz.zcraft.ostella.network.Router;
import xyz.zcraft.ostella.service.AsyncService;
import xyz.zcraft.ostella.service.CacheService;
import xyz.zcraft.ostella.service.MissVisualizeService;
import xyz.zcraft.ostella.service.RenderService;
import xyz.zcraft.ostella.snapshot.SnapshotRenderer;
import xyz.zcraft.ostella.snapshot.SnapshotRequest;
import xyz.zcraft.ostella.snapshot.SnapshotScene;
import xyz.zcraft.ostella.util.Scores;
import xyz.zcraft.ostella.util.TokenManager;
import xyz.zcraft.ostella.util.WeightedRandom;
import xyz.zcraft.osu.model.BeatmapExtended;
import xyz.zcraft.osu.model.Mod;
import xyz.zcraft.osu.model.Score;
import xyz.zcraft.osu.parser.*;
import xyz.zcraft.osu.parser.data.PerformanceState;
import xyz.zcraft.osu.parser.data.beatmap.BeatmapSpecs;
import xyz.zcraft.osu.parser.data.beatmap.OsuBeatmap;
import xyz.zcraft.osu.parser.data.beatmap.WindowDifficulty;
import xyz.zcraft.osu.parser.data.replay.HitEvent;
import xyz.zcraft.osu.parser.data.replay.OsuReplay;
import xyz.zcraft.osu.parser.data.replay.ReplayAnalyze;
import xyz.zcraft.osu.parser.data.replay.WdPerform;
import xyz.zcraft.osu.parser.exception.AnalyzeException;
import xyz.zcraft.osu.parser.exception.ParseException;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;

import static xyz.zcraft.ostella.util.RequestUtil.requirePathInt;
import static xyz.zcraft.ostella.util.RequestUtil.requirePathScoreId;

public class AnalyzeController {
    private static final Logger LOG = LogManager.getLogger(AnalyzeController.class);
    private static final int PERFORMANCE_GRAPH_MAX_POINTS = 120;

    private static final Gson GSON = new Gson();

    final RenderService renderer;
    final AsyncService executor;
    final TokenManager tokenManager;
    final Router router;
    final PerfPlusApi perfPlusApi;

    public AnalyzeController(Router router) {
        this.router = router;
        this.tokenManager = router.tokenManager;
        this.renderer = router.renderer;
        this.executor = router.executor;
        this.perfPlusApi = new PerfPlusApi(router.conf.performancePlus().endpoint());
    }

    private static PerformanceGraphData buildPerformanceGraphData(OsuBeatmap beatmap,
                                                                  ReplayAnalyze analyze,
                                                                  Score score)
            throws AnalyzeException {
        if (beatmap.getHitObjects() == null || beatmap.getHitObjects().isEmpty()) {
            throw new AnalyzeException("No hit objects found in the beatmap.");
        }

        final long firstObjectTime = beatmap.getHitObjects().getFirst().getTime();
        final long lastObjectTime = beatmap.getHitObjects().getLast().getTime();
        final long mapSpan = Math.max(1, lastObjectTime - firstObjectTime);
        final long windowDurationMs = Math.max(3_000, mapSpan / 50);

        final List<double[]> windowDifficulties = new ArrayList<>();
        final int sampleStep = Math.max(1, (int) Math.ceil(
                beatmap.getHitObjects().size() / (double) PERFORMANCE_GRAPH_MAX_POINTS));
        for (int objectIndex = 0; objectIndex < beatmap.getHitObjects().size(); objectIndex += sampleStep) {
            final long windowStart = beatmap.getHitObjects().get(objectIndex).getTime();
            final long windowEnd = windowStart + windowDurationMs;
            if (windowEnd > lastObjectTime) break;

            windowDifficulties.add(calculatePerformancePoint(beatmap, windowStart, windowEnd, score.getMods()));
        }

        if (windowDifficulties.isEmpty()) {
            windowDifficulties.add(calculatePerformancePoint(beatmap, firstObjectTime,
                    Math.max(firstObjectTime + 1, lastObjectTime), score.getMods()));
        }

        final List<double[]> realtimePp = calculateRealtimePp(
                beatmap, analyze, score.getMods(), score.getMaxCombo());

        final List<Long> misses = objectResultTimes(analyze.events(), HitEvent.HitResult.MISS);
        final List<Long> hit50s = objectResultTimes(analyze.events(), HitEvent.HitResult.MEH);
        final List<Long> hit100s = objectResultTimes(analyze.events(), HitEvent.HitResult.OK);
        final List<Long> sliderTickBreaks = analyze.events().stream()
                .filter(event -> !event.wasHit())
                .filter(event -> event.eventType() == HitEvent.EventType.SLIDER_TICK)
                .map(HitEvent::eventTime)
                .toList();
        final List<Long> sliderEndBreaks = analyze.events().stream()
                .filter(event -> !event.wasHit())
                .filter(event -> event.eventType() == HitEvent.EventType.SLIDER_END)
                .map(HitEvent::eventTime)
                .toList();

        return new PerformanceGraphData(windowDifficulties, realtimePp, misses, hit50s, hit100s,
                sliderTickBreaks, sliderEndBreaks, lastObjectTime);
    }

    public static List<double[]> calculateRealtimePp(
            OsuBeatmap beatmap, ReplayAnalyze analyze, List<Mod> mods, Long finalMaxCombo
    ) throws AnalyzeException {
        final List<HitEvent> events = analyze.events();
        final List<double[]> realtimePp = new ArrayList<>();

        final int objectCount = beatmap.getHitObjects().size();
        final int sampleStep = Math.max(1, (int) Math.ceil(objectCount / (double) PERFORMANCE_GRAPH_MAX_POINTS));

        int eventIndex = 0;
        PerformanceState state = new PerformanceState();

        try (var rosuBeatmap = new RosuFFI.Beatmap(beatmap.toBeatmapString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
             var rosuMods = OsuParser.toRosuMods(mods);
             var performance = new RosuFFI.Performance()) {

            performance.mods(rosuMods);

            for (int objectIndex = 0; objectIndex < objectCount; objectIndex++) {
                while (eventIndex < events.size()
                        && events.get(eventIndex).objectIndex() <= objectIndex) {

                    HitEvent event = events.get(eventIndex++);

                    if (event.objectIndex() < objectIndex) {
                        continue;
                    }

                    state.process(event, false);
                }

                boolean lastObject = objectIndex == objectCount - 1;

                if (objectIndex % sampleStep != 0 && !lastObject) {
                    continue;
                }

                ReplayAnalyzer.applyPerformanceState(
                        performance,
                        state,
                        objectIndex + 1L,
                        lastObject && finalMaxCombo != null
                                ? finalMaxCombo
                                : state.maxCombo
                );

                double pp = performance.calculate(rosuBeatmap).asOsu().pp;

                realtimePp.add(new double[]{
                        beatmap.getHitObjects().get(objectIndex).getTime(), pp
                });
            }

        } catch (RuntimeException e) {
            throw new AnalyzeException("Failed to calculate realtime PP", e);
        }

        return realtimePp;
    }

    /**
     * Calculates the PP lost at the moment the target miss occurs.
     */
    public static PPLoss calculateRealtimePpLoss(
            OsuBeatmap beatmap, ReplayAnalyze analyze, int modBits, HitEvent targetMiss
    ) {
        final List<HitEvent> events = analyze.events();
        final int passedObjects = targetMiss.objectIndex() + 1;

        validateTargetMiss(beatmap, events, targetMiss);

        PerformanceState actual = calculateStateAtEvent(events, targetMiss, false);
        PerformanceState withoutMiss = calculateStateAtEvent(events, targetMiss, true);

        double actualPp = ReplayAnalyzer.calculatePp(beatmap, analyze.replay(), modBits, actual, passedObjects);
        double withoutMissPp = ReplayAnalyzer.calculatePp(beatmap, analyze.replay(), modBits, withoutMiss, passedObjects);

        return new PPLoss(withoutMissPp, actualPp);
    }

    /**
     * Calculates how much the target miss changes the PP at the end of the map.
     */
    public static PPLoss calculateFinalPpLoss(
            OsuBeatmap beatmap, ReplayAnalyze analyze, int modBits, HitEvent targetMiss
    ) {
        final List<HitEvent> events = analyze.events();
        final int objectCount = beatmap.getHitObjects().size();

        validateTargetMiss(beatmap, events, targetMiss);

        PerformanceState actual = calculateFinalState(events, objectCount, _ -> false);
        PerformanceState withoutTargetMiss = calculateFinalState(
                events, objectCount, event -> isSameEvent(event, targetMiss));

        double actualPp = ReplayAnalyzer.calculatePp(beatmap, analyze.replay(), modBits, actual, objectCount);
        double withoutMissPp = ReplayAnalyzer.calculatePp(
                beatmap, analyze.replay(), modBits, withoutTargetMiss, objectCount);

        return new PPLoss(withoutMissPp, actualPp);
    }

    /**
     * Calculates the final PP lost to misses and slider breaks while preserving 100s and 50s.
     */
    public static PPLoss calculateTotalMissPpLoss(
            OsuBeatmap beatmap, ReplayAnalyze analyze, int modBits
    ) {
        final List<HitEvent> events = analyze.events();
        final int objectCount = beatmap.getHitObjects().size();

        PerformanceState actual = calculateFinalState(events, objectCount, _ -> false);
        PerformanceState withoutMisses = calculateFinalState(events, objectCount,
                event -> event.isAnalysisMiss() || (event.isObjectStart()
                        && event.hitResult() == HitEvent.HitResult.MISS));

        double actualPp = ReplayAnalyzer.calculatePp(beatmap, analyze.replay(), modBits, actual, objectCount);
        double withoutMissPp = ReplayAnalyzer.calculatePp(
                beatmap, analyze.replay(), modBits, withoutMisses, objectCount);

        return new PPLoss(withoutMissPp, actualPp);
    }

    static PerformanceState calculateStateAtEvent(
            List<HitEvent> events, HitEvent targetEvent, boolean replaceTargetMiss
    ) {
        PerformanceState state = new PerformanceState();

        for (HitEvent event : events) {
            boolean isTarget = event == targetEvent || event.equals(targetEvent);
            state.process(event, replaceTargetMiss && isTarget);

            if (isTarget) {
                return state;
            }
        }

        throw new IllegalArgumentException("Target event does not belong to this replay analysis");
    }

    static PerformanceState calculateFinalState(
            List<HitEvent> events, int objectCount, Predicate<HitEvent> replaceMiss
    ) {
        PerformanceState state = new PerformanceState();

        for (HitEvent event : events) {
            if (event.objectIndex() < 0 || event.objectIndex() >= objectCount) {
                continue;
            }

            state.process(event, replaceMiss.test(event));
        }

        return state;
    }

    private static void validateTargetMiss(
            OsuBeatmap beatmap, List<HitEvent> events, HitEvent targetMiss
    ) {
        int passedObjects = targetMiss.objectIndex() + 1;
        if (!targetMiss.isAnalysisMiss()
                || passedObjects <= 0 || passedObjects > beatmap.getHitObjects().size()) {
            throw new IllegalArgumentException("Target event is not a valid miss");
        }

        if (events.stream().noneMatch(event -> isSameEvent(event, targetMiss))) {
            throw new IllegalArgumentException("Target event does not belong to this replay analysis");
        }
    }

    private static boolean isSameEvent(HitEvent event, HitEvent targetEvent) {
        return event == targetEvent || event.equals(targetEvent);
    }

    private static double[] calculatePerformancePoint(OsuBeatmap beatmap, long start, long end, List<Mod> mods)
            throws AnalyzeException {
        try {
            final var difficulty = BeatmapAnalyzer.calculateWindowDifficulty(beatmap, start, end, mods);
            return new double[]{start + (end - start) / 2.0, difficulty.getValue()};
        } catch (RuntimeException e) {
            throw new AnalyzeException("Failed to calculate window difficulty around " + start, e);
        }
    }

    private static List<Long> objectResultTimes(List<HitEvent> events,
                                                HitEvent.HitResult result) {
        return events.stream()
                .filter(HitEvent::isObjectStart)
                .filter(event -> event.hitResult() == result)
                .map(HitEvent::eventTime)
                .toList();
    }

    private static java.awt.image.BufferedImage snapshotBackground(SnapshotScene scene) {
        // Prefer the original extracted beatmap background; remote cover art is a fallback.
        try {
            var beatmap = scene.analyze().beatmap();
            for (var event : beatmap.getBgAndVideoEvents()) {
                if (!(event instanceof OsuBeatmap.Event.BackgroundEvent background)) continue;
                String filename = background.getFileName().replace("\"", "");
                Path directory = CacheService.getBeatmapPath(beatmap.getBeatmapId()).toAbsolutePath().getParent();
                Path file = directory.resolve(filename).normalize();
                if (file.startsWith(directory) && java.nio.file.Files.isRegularFile(file)) {
                    return javax.imageio.ImageIO.read(file.toFile());
                }
                if (beatmap.getBeatmapSetId() != null && CacheService.existingCachePath("BEATMAPSET", beatmap.getBeatmapSetId()) != null) {
                    var bytes = CacheService.extractFile(beatmap.getBeatmapSetId(), filename);
                    if (bytes.isPresent())
                        return javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(bytes.get()));
                }
            }
            Long setId = beatmap.getBeatmapSetId();
            if (setId != null && setId > 0) {
                String cached = CacheService.getImageSrc("https://assets.ppy.sh/beatmaps/" + setId + "/covers/raw.jpg");
                if (!cached.isBlank()) {
                    Path file = Path.of(cached.substring("http://ostella-cache/".length()));
                    return javax.imageio.ImageIO.read(file.toFile());
                }
            }
        } catch (Exception e) {
            LOG.debug("Snapshot background unavailable: {}", e.getMessage());
        }
        return null;
    }

    private static WdPerform getHighlight(ReplayAnalyze ra) throws AnalyzeException {
        List<Mod> mods;
        if (ra.replay().replayInfo() != null && ra.replay().replayInfo().mods() != null) {
            mods = ra.replay().replayInfo().mods();
        } else try (var legacyMods = RosuFFI.Mods.fromBits(ra.replay().mods(), RosuFFI.Mode.Osu)) {
            mods = java.util.Arrays.asList(GSON.fromJson(legacyMods.json(), Mod[].class));
        }

        List<WdPerform> performs = BeatmapAnalyzer
                .getWindowDifficulties(ra.beatmap(), Duration.ofSeconds(20), mods)
                .stream()
                .map(wd -> calculatePerform(ra, wd))
                .toList();

        if (performs.isEmpty()) {
            throw new AnalyzeException("No valid highlight windows found");
        }

        double maxWdScore = performs.stream()
                .mapToDouble(WdPerform::wdScore)
                .max()
                .orElse(0);
        if (maxWdScore <= 0) {
            return performs.getFirst();
        }

        WeightedRandom<WdPerform> wdPerforms = new WeightedRandom<>();

        performs.stream()
                .filter(e -> e.wdScore() > maxWdScore * 0.75)
                .forEach(e -> wdPerforms.add(e, Math.pow(e.wdScore(), 2)));

        return wdPerforms.isEmpty() ? performs.getFirst() : wdPerforms.next();
    }

    private static WdPerform calculatePerform(ReplayAnalyze ra, WindowDifficulty wd) {
        final double acc = ReplayAnalyzer.calculateWindowAccuracy(ra, wd.start(), wd.end());
        return new WdPerform(wd.start(), wd.end(), wd.pp(), acc, wd.pp() * Math.pow(acc, 3));
    }

    public void getScoreAnalysisById(@NotNull Context context) {
        final long scoreId = requirePathScoreId(context, "scoreId");
        context.future(() -> router.getScore(scoreId)
                .thenCompose(score -> {
                    if (score == null) throw new ApiException(ErrorCode.NO_SCORE_FOUND);

                    router.enrichScoreFields(List.of(score), false);

                    final BeatmapExtended beatmap = score.getBeatmap();

                    context.header("X-Beatmap-Id", String.valueOf(beatmap.getId()))
                            .header("X-Score-Id", ScoreId.format(score));

                    final OsuBeatmap osuBeatmap;
                    final BeatmapSpecs diffSpec;
                    try {
                        osuBeatmap = BeatmapParser.parseBeatmap(CacheService.getBeatmapPath(beatmap.getId()));
                        diffSpec = BeatmapAnalyzer.calculateProperties(osuBeatmap, score.getMods());

                        Router.ensurePp(score, osuBeatmap);
                    } catch (ParseException e) {
                        throw new ApiException(ErrorCode.BEATMAP_PARSE_FAILED, e);
                    } catch (AnalyzeException e) {
                        throw new ApiException(ErrorCode.SCORE_PARSE_FAILED, e);
                    }

                    final OsuReplay osuReplay;
                    try {
                        osuReplay = ReplayParser.parseReplay(router.replayController.getReplay(scoreId));
                    } catch (ParseException e) {
                        throw new ApiException(ErrorCode.REPLAY_PARSE_FAILED, e);
                    }

                    final ReplayAnalyze analyze;
                    try {
                        analyze = ReplayAnalyzer.analyze(osuBeatmap, osuReplay);
                    } catch (ParseException e) {
                        throw new ApiException(ErrorCode.REPLAY_PARSE_FAILED, e);
                    }

                    final List<Long> hitErrors = analyze.events().stream()
                            .filter(HitEvent::wasHit)
                            .filter(e -> e.eventType() == HitEvent.EventType.HIT_CIRCLE || e.eventType() == HitEvent.EventType.SLIDER_HEAD)
                            .map(HitEvent::hitTimeOffset)
                            .toList();

                    final List<HitEvent.AimBias> aimBiasAbs = analyze.events().stream()
                            .filter(HitEvent::wasHit)
                            .filter(e -> e.eventType() == HitEvent.EventType.HIT_CIRCLE || e.eventType() == HitEvent.EventType.SLIDER_HEAD)
                            .map(HitEvent::aimBias)
                            .filter(Objects::nonNull)
                            .toList();

                    final List<double[]> hitPos = aimBiasAbs.stream()
                            .map(HitEvent.AimBias::standardize)
                            .map(b -> new double[]{b.theta(), b.distance()})
                            .toList();

                    final List<double[]> hitPosAbs = aimBiasAbs.stream()
                            .map(b -> new double[]{b.theta(), b.distance()})
                            .toList();

                    final List<HitEvent.AimBias> misses = analyze.events().stream()
                            .filter(hitEvent -> !hitEvent.wasHit())
                            .filter(hitEvent -> hitEvent.hitResult() == HitEvent.HitResult.MISS)
                            .filter(e -> e.eventType() == HitEvent.EventType.HIT_CIRCLE || e.eventType() == HitEvent.EventType.SLIDER_HEAD)
                            .map(HitEvent::aimBias)
                            .filter(Objects::nonNull)
                            .filter(b -> b.distance() < diffSpec.attributes().getCircleRadiusInPixel() * 1.2).toList();

                    final List<double[]> missPosAbs = misses.stream()
                            .map(b -> new double[]{b.theta(), b.distance()})
                            .toList();

                    final List<double[]> missPos = misses.stream()
                            .map(HitEvent.AimBias::standardize)
                            .map(b -> new double[]{b.theta(), b.distance()})
                            .toList();

                    final List<Double> aimBiases = aimBiasAbs.stream()
                            .map(HitEvent.AimBias::standardize)
                            .map(b -> b.distance() * (Math.abs(b.theta() - Math.PI) >= (Math.PI / 2) ? 1 : -1))
                            .toList();

                    final double aimBias = aimBiases.isEmpty()
                            ? 0.0
                            : (aimBiases.stream().reduce(0.0, Double::sum)
                            / aimBiases.size() / diffSpec.attributes().getCircleRadiusInPixel());

                    final double avgTimingError = hitErrors.isEmpty() ? 0.0 : (hitErrors.stream().reduce(0L, Long::sum) / (double) hitErrors.size());
                    final PerformanceGraphData performanceGraph;
                    try {
                        performanceGraph = buildPerformanceGraphData(osuBeatmap, analyze, score);
                    } catch (AnalyzeException e) {
                        throw new ApiException(ErrorCode.SCORE_PARSE_FAILED, e);
                    }

                    boolean isLazerScore =
                            osuReplay.gameVersion() > 30000001
                                    && score.getMods().stream()
                                    .map(Mod::getAcronym)
                                    .noneMatch(s -> Objects.equals(s, "CL") || Objects.equals(s, "V2"));

                    HashMap<HitEvent.HitResult, Integer> simResult = new HashMap<>();
                    analyze.events().stream()
                            .filter(e -> e.eventType().equals(HitEvent.EventType.HIT_CIRCLE)
                                    || e.eventType().equals(HitEvent.EventType.SLIDER_HEAD))
                            .forEach(e -> simResult.merge(e.hitResult(), 1, Integer::sum));

                    final Integer simGreat = simResult.getOrDefault(HitEvent.HitResult.PERFECT, 0);
                    final Integer simOk = simResult.getOrDefault(HitEvent.HitResult.OK, 0);
                    final Integer simMeh = simResult.getOrDefault(HitEvent.HitResult.MEH, 0);
                    final Integer simMiss = simResult.getOrDefault(HitEvent.HitResult.MISS, 0);

                    String simHitResult = simGreat + " / " + simOk + " / " + simMeh + " / " + simMiss;

                    boolean doSimMatch =
                            simGreat == Scores.getGreatCount(score)
                                    && simOk == Scores.getOkCount(score)
                                    && simMeh == Scores.getMehCount(score)
                                    && simMiss == Scores.getMissCount(score);

                    return perfPlusApi.calculate(score)
                            .exceptionally(error -> {
                                LOG.warn("Could not calculate performance+ for score {}. "
                                                + "Rendering analysis without its skill breakdown.",
                                        ScoreId.format(score), error);
                                return null;
                            })
                            .thenApply(performancePlus -> new ScoreAnalysisData(
                                    score, diffSpec, hitErrors, hitPos, hitPosAbs,
                                    missPos, missPosAbs, aimBias, avgTimingError, analyze,
                                    performanceGraph, performancePlus, isLazerScore, doSimMatch, simHitResult));
                })
                .thenCompose(data -> ImageResponse.respond(context, data, ScoreAnalysisData::responseData, renderer::renderScoreAnalysis, renderer.getRenderExecutor())));
    }

    public void getMisses(@NotNull Context context) {
        final long scoreId = requirePathScoreId(context, "scoreId");
        context.future(() -> router.getScore(scoreId)
                .thenApply(score -> getReplayAnalyze(context, score))
                .thenApply(analyze -> {
                    var misses = analyze.misses();
                    return getMissArr(misses);
                })
                .thenAccept(arr -> context.status(200).result(new Response(true, "Success", arr).toString())));
    }

    private @NonNull JsonArray getMissArr(List<HitEvent> misses) {
        JsonArray arr = new JsonArray();
        for (int i = 0; i < misses.size(); i++) {
            JsonObject object = new JsonObject();
            object.addProperty("index", i + 1);
            object.addProperty("time", misses.get(i).analysisTime());
            object.addProperty("type", misses.get(i).isObjectStart()
                    ? misses.get(i).hitObject().getObjectType().name() : "SLIDER_BREAK");
            arr.add(object);
        }
        return arr;
    }

    public void getScoreHighlight(@NotNull Context context) {
        final long scoreId = requirePathScoreId(context, "scoreId");
        context.future(() -> router.getScore(scoreId)
                .thenApply(score -> getReplayAnalyze(context, score))
                .thenApply(analyze -> {
                    final WdPerform highlight;
                    try {
                        highlight = getHighlight(analyze);
                    } catch (AnalyzeException e) {
                        throw new ApiException(ErrorCode.REPLAY_PARSE_FAILED, e);
                    }
                    JsonObject obj = new JsonObject();
                    obj.addProperty("start", highlight.startTime());
                    obj.addProperty("end", highlight.endTime());
                    obj.addProperty("pp", highlight.beatmapPp());
                    obj.addProperty("acc", highlight.accuracy());
                    obj.addProperty("score", highlight.wdScore());
                    return obj;
                })
                .thenAccept(obj -> context.status(200).result(new Response(true, "Success", obj).toString())));
    }

    private @NonNull ReplayAnalyze getReplayAnalyze(@NonNull Context context, Score score) {
        if (score == null) throw new ApiException(ErrorCode.NO_SCORE_FOUND);
        if (score.getBeatmap() == null) {
            router.enrichScoreFields(List.of(score), false);
        }
        final BeatmapExtended beatmap = score.getBeatmap();
        if (beatmap == null) throw new ApiException(ErrorCode.NO_BEATMAP_FOUND);

        context.header("X-Beatmap-Id", String.valueOf(beatmap.getId()))
                .header("X-Score-Id", ScoreId.format(score));

        final Path rosuPath = CacheService.getBeatmapPath(beatmap.getId());

        Router.ensurePp(score);

        try {
            final OsuBeatmap osuBeatmap = BeatmapParser.parseBeatmap(rosuPath);
            final Path replay = router.replayController.getReplay(score.getId());
            final OsuReplay osuReplay = ReplayParser.parseReplay(replay);

            return ReplayAnalyzer.analyze(osuBeatmap, osuReplay);
        } catch (ParseException e) {
            throw new ApiException(ErrorCode.BEATMAP_PARSE_FAILED, e);
        }
    }

    public void visualizeMiss(@NotNull Context context) {
        final long scoreId = requirePathScoreId(context, "scoreId");
        final int missIndex = requirePathInt(context, "missIndex");
        context.future(() -> router.getScore(scoreId)
                .thenApply(score -> getReplayAnalyze(context, score))
                .thenApply(analyze -> MissVisualizeService.prepareMiss(analyze, missIndex))
                .thenCompose(data -> ImageResponse.respond(context, data,
                        MissVisualizeService.MissVisualizationData::responseData,
                        MissVisualizeService::renderMiss, Runnable::run)));
    }

    public void snapshotReplay(@NotNull Context context) {
        replayImage(context, false);
    }

    public void clipReplay(@NotNull Context context) {
        replayImage(context, true);
    }

    private void replayImage(Context context, boolean animated) {
        long scoreId = requirePathScoreId(context, "scoreId");
        final SnapshotRequest request;
        final xyz.zcraft.ostella.snapshot.ReplayClip.Window window;
        try {
            request = SnapshotRequest.fromQuery(context.queryParam("time"), context.queryParam("object"),
                    context.queryParam("miss"), context.queryParam("offset"));
            window = animated ? xyz.zcraft.ostella.snapshot.ReplayClip.Window.parse(
                    context.queryParam("before"), context.queryParam("after")) : null;
        } catch (IllegalArgumentException e) {
            throw new ApiException(ErrorCode.ILLEGAL_ARGUMENT, e.getMessage(), e);
        }
        context.future(() -> router.getScore(scoreId)
                .thenApply(score -> getReplayAnalyze(context, score))
                .thenApply(analyze -> {
                    try {
                        return new SnapshotScene(analyze, request, true);
                    } catch (IllegalArgumentException | ArithmeticException e) {
                        throw new ApiException(ErrorCode.ILLEGAL_ARGUMENT, e.getMessage(), e);
                    }
                })
                .thenCompose(scene -> {
                    context.header("X-Snapshot-Time", Long.toString(scene.time()));
                    if (animated) {
                        var clip = new xyz.zcraft.ostella.snapshot.ReplayClip(scene, window.before(), window.after());
                        context.header("X-Clip-Start", Double.toString(clip.start()));
                        context.header("X-Clip-End", Double.toString(clip.end()));
                        return java.util.concurrent.CompletableFuture.supplyAsync(
                                        () -> clip.render(snapshotBackground(scene)), renderer.getRasterExecutor())
                                .thenAccept(bytes -> context.status(200).contentType("image/gif").result(bytes));
                    }
                    return ImageResponse.respond(context, scene, SnapshotScene::responseData,
                            data -> SnapshotRenderer.render(data, snapshotBackground(data)), renderer.getRasterExecutor());
                }));
    }

    public record PPLoss(
            double withoutMiss,
            double actual
    ) {
    }


}
