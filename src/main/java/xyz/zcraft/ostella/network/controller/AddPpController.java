package xyz.zcraft.ostella.network.controller;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import io.javalin.http.Context;
import xyz.zcraft.ostella.addpp.BpProjection;
import xyz.zcraft.ostella.api.OsuApi;
import xyz.zcraft.ostella.data.score.ScoreType;
import xyz.zcraft.ostella.exception.ApiException;
import xyz.zcraft.ostella.network.ErrorCode;
import xyz.zcraft.ostella.network.Response;
import xyz.zcraft.ostella.network.Router;
import xyz.zcraft.ostella.service.AsyncService;
import xyz.zcraft.ostella.service.CacheService;
import xyz.zcraft.ostella.whatif.RankPpModel;
import xyz.zcraft.ostella.whatif.WhatIfEstimates;
import xyz.zcraft.osu.model.BeatmapExtended;
import xyz.zcraft.osu.parser.OsuParser;
import xyz.zcraft.osu.parser.data.MapConditions;
import xyz.zcraft.osu.parser.data.ScoreAttributes;
import xyz.zcraft.osu.parser.exception.CalculationException;
import xyz.zcraft.osu.parser.exception.ParseException;

import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

public final class AddPpController {
    private final Router router;
    private final Gson gson = new Gson();
    private final AsyncService executor;

    public AddPpController(Router router) {
        this.router = router;
        this.executor = router.executor;
    }

    public void calculatePp(Context ctx) {
        Request request;
        MapConditions conditions;
        try {
            request = parseRequest(ctx);
            if (request.beatmapId() == null) throw new IllegalArgumentException("No beatmap id provided");
            conditions = request.validate();
        } catch (IllegalArgumentException | JsonParseException e) {
            badRequest(ctx, e.getMessage());
            return;
        }

        ctx.future(() -> router.executor.enqueueAsync(() -> calculateMap(request.beatmapId(), conditions))
                .thenAccept(result -> ctx.contentType("application/json")
                        .result(new Response(true, "Success", gson.toJsonTree(result)).toString()))
                .exceptionally(error -> handleError(ctx, error)));
    }

    public void addPp(Context ctx) {
        long uid;
        Request request;
        MapConditions conditions;
        try {
            uid = Long.parseLong(ctx.pathParam("userId"));
            if (uid <= 0) throw new IllegalArgumentException("User id must be a positive integer");
            request = parseRequest(ctx);
            conditions = request.validate();
        } catch (IllegalArgumentException | JsonParseException e) {
            badRequest(ctx, e.getMessage());
            return;
        }

        var calculation = request.beatmapId() == null
                ? CompletableFuture.completedFuture(new Calculated(request.pp(), null, true))
                : router.executor.enqueueAsync(() -> calculateMap(request.beatmapId(), conditions));

        ctx.future(() -> calculation.thenCompose(calculated -> {
                    var user = router.executor.enqueueAsync(() -> OsuApi.getUser(router.tokenManager.getTokenData(), uid));
                    var scores = router.executor.enqueueAsync(() -> OsuApi.getUserScores(router.tokenManager.getTokenData(), uid,
                            ScoreType.BEST, OsuApi.MAX_USER_SCORES_LIMIT));
                    return user.thenCombine(scores, (profile, best) -> {
                        if (profile == null) throw new ApiException(ErrorCode.NO_USER_FOUND);
                        if (profile.getStatistics() == null || profile.getStatistics().getPp() == null)
                            throw new IllegalStateException();
                        var plays = best.stream().map(score -> {
                            if (score.getBeatmap() == null || score.getBeatmap().getId() == null || score.getPp() == null)
                                throw new IllegalStateException();
                            return new BpProjection.Play(score.getBeatmap().getId(), score.getPp());
                        }).toList();
                        int count = request.count() == null ? 1 : request.count();
                        var projected = BpProjection.project(
                                profile.getStatistics().getPp(), plays, calculated.pp(),
                                count, request.beatmapId(), OsuApi.MAX_USER_SCORES_LIMIT
                        );
                        var rankSamples = new HashSet<>(router.whatIf.getModelAround(projected.after(), null).samples());
                        if (projected.before() > 0)
                            rankSamples.addAll(router.whatIf.getModelAround(projected.before(), null).samples());
                        return new Result(
                                profile.getUsername(), uid, profile.getStatistics().getGlobalRank(),
                                projected.before(), projected.after(), projected.change(), calculated.pp(), count, plays.size(),
                                projected.positions(), projected.replaced(), calculated.map(),
                                WhatIfEstimates.project(
                                        RankPpModel.from(rankSamples),
                                        projected.before(),
                                        projected.after(),
                                        profile.getStatistics().getGlobalRank()
                                ),
                                calculated.ranked()
                        );
                    });
                }).thenAccept(result -> ctx.contentType("application/json")
                        .result(new Response(true, "Success", gson.toJsonTree(result)).toString()))
                .exceptionally(error -> handleError(ctx, error)));
    }

    private Request parseRequest(Context ctx) {
        Request request = gson.fromJson(ctx.body(), Request.class);
        if (request == null) throw new IllegalArgumentException("No arguments provided");
        return request;
    }

    private Void handleError(Context ctx, Throwable error) {
        Throwable cause = error;
        while (cause instanceof CompletionException && cause.getCause() != null) cause = cause.getCause();
        if (cause instanceof IllegalArgumentException) {
            badRequest(ctx, cause.getMessage());
            return null;
        }
        throw new CompletionException(cause);
    }

    private Calculated calculateMap(long id, MapConditions conditions) {
        BeatmapExtended map = CacheService.getBeatmapJsonCache(id)
                .orElseGet(() -> executor.enqueueAsync(() -> OsuApi.getBeatmap(router.tokenManager.getTokenData(), id)).join());

        if (map == null) throw new ApiException(ErrorCode.NO_BEATMAP_FOUND);

        if (!"osu".equals(map.getMode()))
            throw new IllegalArgumentException("PP calculation only supports std maps");

        final ScoreAttributes attr;
        try {
            attr = OsuParser.getScoreAttributes(CacheService.getBeatmapPath(id), conditions);
        } catch (CalculationException e) {
            throw new ApiException(ErrorCode.CALCULATION_FAILED, "Failed to calculate score with conditions");
        } catch (ParseException e) {
            throw new ApiException(ErrorCode.BEATMAP_PARSE_FAILED);
        }

        String title = map.getBeatmapset() == null
                ? "m" + id
                : map.getBeatmapset().getArtist() + " - " + map.getBeatmapset().getTitle();
        return new Calculated(
                attr.performance().pp(),
                new MapResult(id, title, map.getVersion(), attr),
                "ranked".equals(map.getStatus())
        );
    }

    private void badRequest(Context ctx, String message) {
        ctx.status(400).contentType("application/json").result(new Response(false, message, null).toString());
    }

    public record Request(Double pp, Integer count, Long beatmapId, List<String> conditions) {
        public MapConditions validate() {
            if ((pp == null) == (beatmapId == null))
                throw new IllegalArgumentException("No argument provided");
            if (beatmapId != null) {
                if (beatmapId <= 0 || (count != null && count != 1))
                    throw new IllegalArgumentException("Invalid beatmap id");
                return MapConditions.parse(conditions);
            }
            if (!Double.isFinite(pp) || pp <= 0 || count == null || count < 1
                    || (conditions != null && !conditions.isEmpty()))
                throw new IllegalArgumentException("PP and count must be positive");
            return null;
        }
    }

    public record MapResult(long id, String title, String difficulty, ScoreAttributes attr) {
    }

    public record Result(String username, long userId, Long rank, double beforePp, double afterPp, double change,
                         double scorePp, int count, int sampled, List<Integer> positions, boolean replaced,
                         MapResult map, WhatIfEstimates.RankProjection rankProjection, boolean ranked) {
    }

    private record Calculated(double pp, MapResult map, boolean ranked) {
    }
}
