package xyz.zcraft.ostella.service;

import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Route;
import com.microsoft.playwright.TimeoutError;
import lombok.Getter;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.thymeleaf.TemplateEngine;
import org.thymeleaf.context.Context;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;
import org.thymeleaf.templateresolver.FileTemplateResolver;
import xyz.zcraft.ostella.data.UserPerformanceSummary;
import xyz.zcraft.ostella.data.beatmap.BeatmapAnalysisData;
import xyz.zcraft.ostella.data.mp.MultiplayerResultData;
import xyz.zcraft.ostella.data.score.ScoreAnalysisData;
import xyz.zcraft.ostella.data.score.ScoreCategoryTotals;
import xyz.zcraft.ostella.data.score.ScoreEntry;
import xyz.zcraft.ostella.exception.ApiException;
import xyz.zcraft.ostella.network.ErrorCode;
import xyz.zcraft.ostella.network.controller.ScoreController;
import xyz.zcraft.ostella.network.controller.UserController;
import xyz.zcraft.ostella.util.*;
import xyz.zcraft.osu.model.*;
import xyz.zcraft.osu.parser.data.beatmap.BeatmapSpecs;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;

public class RenderService implements AutoCloseable {
    private static final Logger LOG = LogManager.getLogger(RenderService.class);
    private static final Path LOCAL_TEMPLATES_PATH = Path.of("templates");
    private static final Path LOCAL_ASSETS_PATH = LOCAL_TEMPLATES_PATH.resolve("assets");
    private static final Map<String, String> BUNDLED_DEPENDENCIES = Map.of(
            "/vendor/echarts/echarts.min.js", "echarts.js",
            "/vendor/chartjs/chart.js", "chart.js"
    );
    private static final Map<String, byte[]> BUNDLED = loadBundled();
    @Getter
    private final ExecutorService renderExecutor;
    @Getter
    private final ExecutorService rasterExecutor;
    private final xyz.zcraft.image.HtmlRenderer htmlRenderer;
    private final TemplateEngine templateEngine;
    private final TemplateEngine templateEngineLocal;

    public RenderService(int maxWorkers) {
        if (maxWorkers <= 0) {
            throw new IllegalArgumentException("maxWorkers must be greater than 0: " + maxWorkers);
        }

        this.htmlRenderer = new xyz.zcraft.image.HtmlRenderer(maxWorkers, 256, 30000, RenderService::setupRoutes);
        this.renderExecutor = htmlRenderer.executor();
        this.rasterExecutor = Executors.newFixedThreadPool(maxWorkers,
                Thread.ofPlatform().name("ostella-raster-", 0).factory());

        LOG.info("Initializing template resolver");
        ClassLoaderTemplateResolver resolver = new ClassLoaderTemplateResolver();
        resolver.setTemplateMode(TemplateMode.HTML);
        resolver.setPrefix("/template/"); // Looks in src/main/resources/template/
        resolver.setCacheable(false);
        resolver.setSuffix(".html");

        templateEngine = new TemplateEngine();
        templateEngine.setTemplateResolver(resolver);

        FileTemplateResolver resolverLocal = new FileTemplateResolver();
        resolverLocal.setTemplateMode(TemplateMode.HTML);
        resolverLocal.setSuffix(".html");
        resolverLocal.setCacheable(false);
        resolverLocal.setCheckExistence(true);

        templateEngineLocal = new TemplateEngine();
        templateEngineLocal.setTemplateResolver(resolverLocal);

        LOG.info("Configured {} lazy Playwright render workers", maxWorkers);

        try {
            Files.createDirectories(LOCAL_TEMPLATES_PATH);
            Files.createDirectories(LOCAL_ASSETS_PATH);
        } catch (IOException e) {
            LOG.error("Failed to create local templates or assets directory", e);
        }
    }

    private static Map<String, byte[]> loadBundled() {
        final Map<String, byte[]> deps = new HashMap<>();

        BUNDLED_DEPENDENCIES.forEach((res, name) -> {
            try (var stream = RenderService.class.getResourceAsStream(res)) {
                if (stream == null) throw new IllegalStateException("Missing bundled " + name);
                final byte[] bytes = stream.readAllBytes();
                deps.put(name, bytes);
                LOG.info("Loaded bundled {} ({} bytes)", name, bytes.length);
            } catch (IOException e) {
                throw new IllegalStateException("Cannot load bundled dependency " + res, e);
            }
        });

        return deps;
    }

    private static void setupRoutes(BrowserContext context) {
        context.route("http://ostella-cache/**", route -> {
            String url = route.request().url();
            String filename = url.substring(url.lastIndexOf('/') + 1);

            Path imagePath = CacheService.getImagePathFromFilename(filename);

            route.fulfill(new Route.FulfillOptions().setPath(imagePath));
        });

        context.route("http://local-asset/**", route -> {
            String url = route.request().url();
            try {
                java.net.URI uri = java.net.URI.create(url);
                String rawPath = uri.getPath();
                String filename = rawPath == null ? "" : (rawPath.startsWith("/") ? rawPath.substring(1) : rawPath);
                Path base = LOCAL_ASSETS_PATH.toAbsolutePath().normalize();
                Path imagePath = base.resolve(filename).normalize();
                if (!imagePath.startsWith(base) || !Files.isRegularFile(imagePath)) {
                    route.abort();
                    return;
                }
                route.fulfill(new Route.FulfillOptions().setPath(imagePath));
            } catch (Exception e) {
                route.abort();
            }
        });

        BUNDLED.forEach((s, bytes) -> context.route(
                "http://ostella-assets/" + s,
                route -> {
                    LOG.info("Loading asset {} ({} bytes)", s, bytes.length);
                    route.fulfill(new Route.FulfillOptions().setContentType("application/javascript").setBodyBytes(bytes));
                }
        ));
    }

    private byte[] takeScreenshot(String html) {
        try {
            return htmlRenderer.screenshot(html);
        } catch (TimeoutError e) {
            throw new ApiException(ErrorCode.IMAGE_RENDER_TIMEOUT, e.getMessage());
        }
    }

    private Context createContext() {
        Context ctx = new Context();
        //noinspection InstantiationOfUtilityClass
        ctx.setVariable("Colors", new Colors());
        //noinspection InstantiationOfUtilityClass
        ctx.setVariable("Beatmaps", new Beatmaps());
        //noinspection InstantiationOfUtilityClass
        ctx.setVariable("Beatmapsets", new Beatmapsets());
        //noinspection InstantiationOfUtilityClass
        ctx.setVariable("Scores", new Scores());
        //noinspection InstantiationOfUtilityClass
        ctx.setVariable("Users", new Users());
        //noinspection InstantiationOfUtilityClass
        ctx.setVariable("Mods", new Mods());
        //noinspection InstantiationOfUtilityClass
        ctx.setVariable("DiffSpecs", new DiffSpecs());
        //noinspection InstantiationOfUtilityClass
        ctx.setVariable("Osu", new Formats());
        //noinspection InstantiationOfUtilityClass
        ctx.setVariable("cache", new CacheService());
        //noinspection InstantiationOfUtilityClass
        ctx.setVariable("MiscUtil", new MiscUtil());
        //noinspection InstantiationOfUtilityClass
        ctx.setVariable("MPs", new Multiplayers());
        return ctx;
    }

    public byte[] renderUserInfo(UserExtended user, List<Score> topScores) {
        Context ctx = createContext();
        ctx.setVariable("user", user);
        ctx.setVariable("scores", topScores.stream().limit(5).toList());
        ctx.setVariable("performance", UserPerformanceSummary.from(user, topScores));
        ctx.setVariable("activity", Users.getRecentMonthlyActivity(user));
        ctx.setVariable("change", Users.getScoreChange(user));
        ctx.setVariable("time", Instant.now().truncatedTo(ChronoUnit.SECONDS));

        String finalHtml = templateEngine.process("user-info", ctx);
        return takeScreenshot(finalHtml);
    }

    public byte[] renderUserCard(UserExtended user) {
        Context ctx = createContext();
        ctx.setVariable("user", user);

        String finalHtml = templateEngine.process("user-card", ctx);
        return takeScreenshot(finalHtml);
    }

    public byte[] renderScores(
            UserExtended user, List<ScoreEntry> scores,
            List<String> filters,
            String title, String extraTitle
    ) {
        Context ctx = createContext();
        ctx.setVariable("user", user);
        ctx.setVariable("scores", scores.stream().map(ScoreEntry::getScore).toList());
        var lazerDifficulties = new MultiplayerDifficultyCalculator("lazer");
        var stableDifficulties = new MultiplayerDifficultyCalculator("stable");
        ctx.setVariable("scoreStars", scores.stream().map(ScoreEntry::getScore).map(score -> {
            var calculator = score.getLegacyScoreId() != null && score.getLegacyScoreId() > 0
                    ? stableDifficulties : lazerDifficulties;
            return calculator.rating(score, score.getBeatmap(), 0);
        }).toList());
        ctx.setVariable("scorePositions", scores.stream().map(ScoreEntry::getBestIndex).toList());
        ctx.setVariable("scoreExtras", scores.stream().map(ScoreEntry::getExtraString).toList());
        ctx.setVariable("filters", List.copyOf(filters));
        ctx.setVariable("filtered", !filters.isEmpty());
        ctx.setVariable("type", title);
        ctx.setVariable("change", Users.getScoreChange(user));
        ctx.setVariable("time", Instant.now().truncatedTo(ChronoUnit.SECONDS));
        ctx.setVariable("extraTitle", extraTitle);

        String finalHtml = templateEngine.process("score-list", ctx);

        return takeScreenshot(finalHtml);
    }

    public byte[] renderDerankedBest(
            UserExtended user, List<ScoreEntry> scores, long newRank, double newPp, double bonusPp,
            ScoreCategoryTotals<Integer> counts, ScoreCategoryTotals<Double> ppCounts, List<String> filters, String extraTitle
    ) {
        Context ctx = createContext();
        ctx.setVariable("user", user);
        ctx.setVariable("scores", scores);
        var lazerDifficulties = new MultiplayerDifficultyCalculator("lazer");
        var stableDifficulties = new MultiplayerDifficultyCalculator("stable");
        ctx.setVariable("scoreStars", scores.stream().map(ScoreEntry::getScore).map(score -> {
            var calculator = score.getLegacyScoreId() != null && score.getLegacyScoreId() > 0
                    ? stableDifficulties : lazerDifficulties;
            return calculator.rating(score, score.getBeatmap(), 0);
        }).toList());
        ctx.setVariable("time", Instant.now().truncatedTo(ChronoUnit.SECONDS));
        ctx.setVariable("newGlobalRank", newRank);
        ctx.setVariable("newPp", newPp);
        ctx.setVariable("bonusPp", bonusPp);
        ctx.setVariable("counts", counts);
        ctx.setVariable("countsPp", ppCounts);
        ctx.setVariable("filters", filters);
        ctx.setVariable("extraTitle", extraTitle);

        String finalHtml = templateEngine.process("deranked-score-list", ctx);

        return takeScreenshot(finalHtml);
    }

    public byte[] renderReworkedBest(UserController.ReworkedBestData data) {
        Context ctx = createContext();
        ctx.setVariable("user", data.user());
        ctx.setVariable("scores", data.scores().subList(0, Math.min(data.scores().size(), 20)));
        ctx.setVariable("livePp", data.livePp());
        ctx.setVariable("localPp", data.localPp());
        ctx.setVariable("playcountPp", data.playcountPp());
        ctx.setVariable("ppTypes", data.ppTypes());
        ctx.setVariable("ppVersion", data.ppVersion());
        ctx.setVariable("ppDesc", data.ppDesc());
        ctx.setVariable("time", Instant.now().truncatedTo(ChronoUnit.SECONDS));

        String finalHtml = templateEngine.process("reworked-score-list", ctx);

        return takeScreenshot(finalHtml);
    }

    public byte[] renderMapLeaderboard(BeatmapExtended map, List<Score> scores, double ppMax) {
        Context ctx = createContext();
        ctx.setVariable("beatmap", map);
        ctx.setVariable("scores", scores);
        ctx.setVariable("ppMax", ppMax);
        ctx.setVariable("time", Instant.now().truncatedTo(ChronoUnit.SECONDS));

        String finalHtml = templateEngine.process("map-leaderboard", ctx);

        return takeScreenshot(finalHtml);
    }

    public byte[] renderMultiplayerResult(MultiplayerResultData result) {
        Context ctx = createContext();
        ctx.setVariable("result", result);
        ctx.setVariable("time", Instant.now().truncatedTo(ChronoUnit.SECONDS));

        String finalHtml = templateEngine.process("multiplayer-room-result", ctx);
        return takeScreenshot(finalHtml);
    }

    public byte[] renderLeaderboard(List<User> users) {
        Context ctx = createContext();
        ctx.setVariable("users", users);
        ctx.setVariable("time", Instant.now().truncatedTo(ChronoUnit.SECONDS));

        String finalHtml = templateEngine.process("user-leaderboard", ctx);

        return takeScreenshot(finalHtml);
    }

    public byte[] renderBeatmap(BeatmapExtended map, BeatmapSpecs spec, List<Double> diff) {
        Context ctx = createContext();
        ctx.setVariable("beatmap", map);
        ctx.setVariable("diff", spec);
        ctx.setVariable("calDiff", diff);
        ctx.setVariable("time", Instant.now().truncatedTo(ChronoUnit.SECONDS));

        String finalHtml = templateEngine.process("beatmap", ctx);

        return takeScreenshot(finalHtml);
    }

    public byte[] renderBeatmapAnalysis(BeatmapAnalysisData analysis) {
        Context ctx = createContext();
        ctx.setVariable("analysis", analysis);
        ctx.setVariable("beatmap", analysis.beatmap());
        ctx.setVariable("diff", analysis.diff());
        ctx.setVariable("performancePlus", analysis.performance());
        ctx.setVariable("types", analysis.types());
        ctx.setVariable("aimTypes", analysis.aimTypes());
        ctx.setVariable("time", Instant.now().truncatedTo(ChronoUnit.SECONDS));

        String finalHtml = templateEngine.process("beatmap-analysis", ctx);
        return takeScreenshot(finalHtml);
    }

    public byte[] renderScore(Score score, BeatmapSpecs spec, Double calPp, boolean replayPresent, Double ppFc) {
        Context ctx = createContext();
        ctx.setVariable("score", score);
        ctx.setVariable("diff", spec);
        ctx.setVariable("ppSafe", score.getPp() == null ? calPp : score.getPp());
        ctx.setVariable("ppFc", ppFc);
        ctx.setVariable("time", Instant.now().truncatedTo(ChronoUnit.SECONDS));
        ctx.setVariable("replayPresent", replayPresent);

        String finalHtml = templateEngine.process("single-score", ctx);

        return takeScreenshot(finalHtml);
    }

    public byte[] renderReworkedScore(ScoreController.ScoreComparison data, BeatmapSpecs spec) {
        Context ctx = createContext();
        ctx.setVariable("score", data.score());
        ctx.setVariable("diff", spec);
        ctx.setVariable("current", data.current());
        ctx.setVariable("reworked", data.reworked());
        ctx.setVariable("ppVersion", data.ppVersion());
        ctx.setVariable("ppDesc", data.ppDesc());
        return takeScreenshot(templateEngine.process("reworked-single-score", ctx));
    }

    public byte[] renderEtxSingle(UserController.EtxData etxData) {
        Context ctx = createContext();
        ctx.setVariable("user", etxData.user());
        ctx.setVariable("data", etxData.data());

        String finalHtml = templateEngine.process("etx-single", ctx);

        return takeScreenshot(finalHtml);
    }

    public byte[] renderScoreAnalysis(ScoreAnalysisData analyzeData) {
        Context ctx = createContext();
        ctx.setVariable("score", analyzeData.score());
        ctx.setVariable("diff", analyzeData.diffSpec());
        ctx.setVariable("time", Instant.now().truncatedTo(ChronoUnit.SECONDS));

        ctx.setVariable("hitErrors", analyzeData.hitErrors());
        ctx.setVariable("hitPositions", analyzeData.hitPositions());
        ctx.setVariable("hitPositionsAbsolute", analyzeData.hitPositionsAbsolute());
        ctx.setVariable("missPositions", analyzeData.missPositions());
        ctx.setVariable("missPositionsAbsolute", analyzeData.missPositionsAbsolute());
        ctx.setVariable("aimBias", analyzeData.aimBias());
        ctx.setVariable("avgTimingError", analyzeData.avgTimingError());
        ctx.setVariable("analyze", analyzeData.replayAnalyze());
        ctx.setVariable("performancePlus", analyzeData.performancePlus());
        ctx.setVariable("performanceData", analyzeData.performanceGraph().windowDifficulties());
        ctx.setVariable("realtimePpData", analyzeData.performanceGraph().realtimePp());
        ctx.setVariable("missTimes", analyzeData.performanceGraph().misses());
        ctx.setVariable("hit50Times", analyzeData.performanceGraph().hit50s());
        ctx.setVariable("hit100Times", analyzeData.performanceGraph().hit100s());
        ctx.setVariable("sliderTickBreakTimes", analyzeData.performanceGraph().sliderTickBreaks());
        ctx.setVariable("sliderEndBreakTimes", analyzeData.performanceGraph().sliderEndBreaks());
        ctx.setVariable("mapEndTime", analyzeData.performanceGraph().mapEndTime());
        ctx.setVariable("isLazerScore", analyzeData.isLazerScore());
        ctx.setVariable("doSimMatch", analyzeData.doSimMatch());
        ctx.setVariable("simHitResult", analyzeData.simHitResult());

        String finalHtml = templateEngine.process("score-analysis", ctx);

        return takeScreenshot(finalHtml);
    }

    public byte[] renderBeatmapset(Beatmapset beatmapset) {
        beatmapset.getBeatmaps().sort(Comparator.comparingDouble(Beatmap::getDifficultyRating));

        Context ctx = createContext();
        ctx.setVariable("beatmapset", beatmapset);
        ctx.setVariable("time", Instant.now().truncatedTo(ChronoUnit.SECONDS));

        String finalHtml = templateEngine.process("beatmapset", ctx);

        return takeScreenshot(finalHtml);
    }

    public byte[] renderCustomTemplate(String template, Map<String, Object> variables) {
        Path base = LOCAL_TEMPLATES_PATH.toAbsolutePath().normalize();
        Path resolved = base.resolve(template + ".html").normalize();
        if (!resolved.startsWith(base)) {
            throw new ApiException(ErrorCode.ILLEGAL_ARGUMENT, "Invalid template path");
        }
        Context ctx = createContext();
        variables.forEach(ctx::setVariable);
        ctx.setVariable("time", Instant.now().truncatedTo(ChronoUnit.SECONDS));

        String finalHtml = templateEngineLocal.process(
                resolved.toString(),
                ctx
        );

        return takeScreenshot(finalHtml);
    }

    public Status status() {
        if (renderExecutor instanceof ThreadPoolExecutor pool && rasterExecutor instanceof ThreadPoolExecutor raster) {
            return new Status(pool.getActiveCount() + raster.getActiveCount(), pool.getMaximumPoolSize() + raster.getMaximumPoolSize(),
                    pool.getQueue().size() + raster.getQueue().size(), pool.getCompletedTaskCount() + raster.getCompletedTaskCount());
        }
        return new Status(0, 0, 0, 0);
    }

    @Override
    public void close() {
        LOG.info("Shutting down RenderService executor");
        rasterExecutor.close();
        renderExecutor.close();
    }

    public record Status(int active, int poolSize, int queued, long completed) {
    }
}
