package xyz.zcraft.ostella.data.score;

import lombok.Getter;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jetbrains.annotations.Nullable;
import xyz.zcraft.ostella.service.CacheService;
import xyz.zcraft.ostella.util.Scores;
import xyz.zcraft.osu.model.*;
import xyz.zcraft.osu.parser.*;
import xyz.zcraft.osu.parser.data.beatmap.BeatmapPatternAnalysis;
import xyz.zcraft.osu.parser.data.beatmap.BeatmapSpecs;
import xyz.zcraft.osu.parser.data.beatmap.OsuBeatmap;
import xyz.zcraft.osu.parser.data.replay.OsuReplay;
import xyz.zcraft.osu.parser.data.replay.ReplayAnalyze;
import xyz.zcraft.osu.parser.util.UrEstimator;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static xyz.zcraft.ostella.util.Scores.replayPresent;

public final class ScoreFilter {
    private static final Pattern FILTER_PATTERN = Pattern.compile(
            "(?i)^(acc(?:uracy)?|combo|pp|time|length|len|star|stars|sr|bpm|miss|misses|score|mod|mods|rank|replay"
                    + "|any|title|artist|mapper|genre|language|tag|source|nsfw|video|storyboard|fullcombo|ar|od|cs|hp|type|ur|client)"
                    + "(>=|<=|!=|!~|>|<|=|~)(.+)$"
    );
    private static final Pattern DURATION_PATTERN = Pattern.compile("(?i)^(?:(\\d+)m)?(?:(\\d+(?:\\.\\d+)?)s)?$");
    private static final Pattern REGEX_FILTER_PREFIX_PATTERN = Pattern.compile(
            "(?i)^(?:any|title|artist|mapper|genre|language)(?:=|!=)$"
    );
    private static final Logger LOG = LogManager.getLogger(ScoreFilter.class);
    @Getter
    private final Field field;
    @Getter
    private final Operator operator;
    private final double numericValue;
    private final Set<String> textValues;
    private final Pattern regexValue;
    @Getter
    private final String displayText;
    private final Function<Long, Path> replayProvider;

    private ScoreFilter(
            Field field, Operator operator, double numericValue,
            Set<String> textValues, Pattern regexValue, String displayText,
            Function<Long, Path> replayProvider
    ) {
        this.field = field;
        this.operator = operator;
        this.numericValue = numericValue;
        this.textValues = textValues;
        this.regexValue = regexValue;
        this.displayText = displayText;
        this.replayProvider = replayProvider;
    }

    public static List<ScoreFilter> parseList(String encodedFilters, Function<Long, Path> replayProvider) {
        if (encodedFilters == null || encodedFilters.isBlank()) {
            return List.of();
        }

        List<ScoreFilter> filters = new ArrayList<>();
        for (String token : splitFilterTokens(encodedFilters)) {
            if (token.isBlank()) {
                throw new IllegalArgumentException("Filter cannot be empty");
            }
            filters.add(parse(token, replayProvider));
        }
        return List.copyOf(filters);
    }

    public static ScoreFilter parse(String token, Function<Long, Path> replayProvider) {
        Matcher matcher = FILTER_PATTERN.matcher(token.trim());
        if (!matcher.matches()) {
            throw new IllegalArgumentException("Invalid score filter: " + token);
        }

        Field field = Field.from(matcher.group(1));
        Operator operator = Operator.from(matcher.group(2));
        String value = matcher.group(3).trim();

        if (field.isBoolean() || field == Field.CLIENT || field == Field.RANK) {
            operator = switch (operator) {
                case CONTAINS -> Operator.EQUAL;
                case NOT_CONTAINS -> Operator.NOT_EQUAL;
                default -> operator;
            };
        }

        if (field == Field.MODS) {
            return parseMods(field, operator, value, replayProvider);
        }
        if (field == Field.RANK) {
            return parseRank(field, operator, value, replayProvider);
        }
        if (field.isMetadataText()) {
            return parseMetadataText(field, operator, value, replayProvider);
        }
        if (field.isBoolean() || field == Field.CLIENT) {
            return parseExactValue(field, operator, value, replayProvider);
        }
        if (!operator.isNumeric()) {
            throw new IllegalArgumentException("Filter " + field.label + " does not support operator " + operator.symbol);
        }

        double numericValue = field == Field.LENGTH ? parseDuration(value) : parseNumber(value, token);
        validateRange(field, numericValue);
        String displayValue = formatValue(field, numericValue);
        if (field == Field.ACCURACY) numericValue = BigDecimal.valueOf(numericValue).movePointLeft(2).doubleValue();
        return new ScoreFilter(
                field, operator, numericValue, Set.of(), null,
                field.label + " " + operator.display + " " + displayValue, replayProvider
        );
    }

    private static ScoreFilter parseMods(Field field, Operator operator, String value, Function<Long, Path> replayProvider) {
        if (!operator.isText()) {
            throw new IllegalArgumentException("Mods only supports ~, !~, = and !=");
        }

        Set<String> mods = parseMods(value);
        String displayValue = mods.isEmpty() ? "NM" : String.join("", mods.stream().sorted().toList());
        return new ScoreFilter(
                field, operator, Double.NaN, mods, null,
                field.label + " " + operator.display + " " + displayValue, replayProvider
        );
    }

    private static ScoreFilter parseRank(Field field, Operator operator, String value, Function<Long, Path> replayProvider) {
        if (!operator.isNumeric()) {
            throw new IllegalArgumentException("Rank only supports >, >=, <, <=, =, !=, ~ and !~");
        }
        String rank = normalizeRank(value);
        Integer rankValue = rankValue(rank);
        if (rankValue == null) {
            throw new IllegalArgumentException("Invalid rank: " + value);
        }
        return new ScoreFilter(field, operator, rankValue, Set.of(rank), null,
                field.label + " " + operator.display + " " + rank, replayProvider);
    }

    private static String normalizeRank(String rank) {
        return switch (rank.toUpperCase(Locale.ROOT)) {
            case "SSH" -> "XH";
            case "SS" -> "X";
            default -> rank.toUpperCase(Locale.ROOT);
        };
    }

    private static Integer rankValue(String rank) {
        return switch (normalizeRank(rank)) {
            case "XH" -> 8;
            case "X" -> 7;
            case "SH" -> 6;
            case "S" -> 5;
            case "A" -> 4;
            case "B" -> 3;
            case "C" -> 2;
            case "D" -> 1;
            case "F" -> 0;
            default -> null;
        };
    }

    private static ScoreFilter parseMetadataText(
            Field field, Operator operator, String value, Function<Long, Path> replayProvider
    ) {
        if (!operator.isText()) {
            throw new IllegalArgumentException(field.label + " only supports ~, !~, = and !=");
        }
        if (value.isBlank()) {
            throw new IllegalArgumentException(field.label + " cannot be empty");
        }
        Pattern regex = null;
        if (isRegexValue(value)) {
            if (operator != Operator.CONTAINS && operator != Operator.NOT_CONTAINS) {
                throw new IllegalArgumentException("Regular expressions only support = and !=");
            }
            String expression = value.substring(1, value.length() - 1);
            if (expression.isEmpty()) {
                throw new IllegalArgumentException("Regular expression cannot be empty");
            }
            try {
                regex = Pattern.compile(expression, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
            } catch (java.util.regex.PatternSyntaxException e) {
                throw new IllegalArgumentException("Invalid regular expression: " + e.getDescription(), e);
            }
        }
        return new ScoreFilter(
                field, operator, Double.NaN, Set.of(value.toLowerCase(Locale.ROOT)), regex,
                field.label + " " + operator.display + " " + value, replayProvider
        );
    }

    private static ScoreFilter parseExactValue(Field field, Operator operator, String value, Function<Long, Path> replayProvider) {
        if (operator != Operator.EQUAL && operator != Operator.NOT_EQUAL) {
            throw new IllegalArgumentException(field.label + " only supports =, !=, ~ and !~");
        }
        String normalized = value.toLowerCase(Locale.ROOT);
        if (field == Field.CLIENT) {
            if (!normalized.equals("lazer") && !normalized.equals("stable")) {
                throw new IllegalArgumentException("Client must be lazer or stable");
            }
        } else if (!normalized.equals("true") && !normalized.equals("false")) {
            throw new IllegalArgumentException(field.label + " must be true or false");
        }
        return new ScoreFilter(
                field, operator, Double.NaN, Set.of(normalized), null,
                field.label + " " + operator.display + " " + normalized,
                replayProvider
        );
    }

    private static boolean isRegexValue(String value) {
        return value.length() >= 2 && value.startsWith("[") && value.endsWith("]");
    }

    private static List<String> splitFilterTokens(String encodedFilters) {
        List<String> tokens = new ArrayList<>();
        int start = 0;
        int bracketDepth = 0;
        int parameterDepth = 0;
        boolean escaped = false;
        for (int index = 0; index < encodedFilters.length(); index++) {
            char character = encodedFilters.charAt(index);
            if (escaped) {
                escaped = false;
                continue;
            }
            if (character == '\\' && bracketDepth > 0) {
                escaped = true;
            } else if (character == '[') {
                if (bracketDepth > 0
                        || REGEX_FILTER_PREFIX_PATTERN.matcher(encodedFilters.substring(start, index)).matches()) {
                    bracketDepth++;
                }
            } else if (character == ']' && bracketDepth > 0) {
                bracketDepth--;
            } else if (character == '(' && bracketDepth == 0
                    && (parameterDepth > 0 || encodedFilters.substring(start, index).trim().matches("(?i)^mods?(?:=|!=|~|!~).*"))) {
                parameterDepth++;
            } else if (character == ')' && bracketDepth == 0 && parameterDepth > 0) {
                parameterDepth--;
            } else if (character == ',' && bracketDepth == 0 && parameterDepth == 0) {
                tokens.add(encodedFilters.substring(start, index));
                start = index + 1;
            }
        }
        if (bracketDepth != 0) {
            throw new IllegalArgumentException("Unclosed regular expression filter");
        }
        tokens.add(encodedFilters.substring(start));
        return tokens;
    }

    private static Set<String> parseMods(String value) {
        return ModSettings.parse(value).stream().map(ModSettings::format).collect(java.util.stream.Collectors.toSet());
    }

    private static double parseNumber(String value, String token) {
        try {
            double number = Double.parseDouble(value);
            if (!Double.isFinite(number)) {
                throw new NumberFormatException();
            }
            return number;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid numeric value in filter: " + token, e);
        }
    }

    private static double parseDuration(String value) {
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        if (normalized.contains(":")) {
            String[] parts = normalized.split(":", -1);
            if (parts.length != 2) {
                throw new IllegalArgumentException("Invalid beatmap length: " + value);
            }
            double minutes = parseNumber(parts[0], value);
            double seconds = parseNumber(parts[1], value);
            if (minutes < 0 || seconds < 0 || seconds >= 60) {
                throw new IllegalArgumentException("Invalid beatmap length: " + value);
            }
            return minutes * 60 + seconds;
        }

        Matcher matcher = DURATION_PATTERN.matcher(normalized);
        if (matcher.matches() && (matcher.group(1) != null || matcher.group(2) != null)) {
            double minutes = matcher.group(1) == null ? 0 : parseNumber(matcher.group(1), value);
            double seconds = matcher.group(2) == null ? 0 : parseNumber(matcher.group(2), value);
            return minutes * 60 + seconds;
        }
        return parseNumber(normalized, value);
    }

    private static void validateRange(Field field, double value) {
        if (value < 0) {
            throw new IllegalArgumentException(field.label + " cannot be negative");
        }
        if (field == Field.ACCURACY && value > 100) {
            throw new IllegalArgumentException("Accuracy must be between 0 and 100");
        }
    }

    private static String formatValue(Field field, double value) {
        return switch (field) {
            case ACCURACY -> formatNumber(value) + "%";
            case COMBO -> formatNumber(value) + "x";
            case PP -> formatNumber(value) + "pp";
            case LENGTH -> formatDuration(value);
            case STAR -> formatNumber(value) + "★";
            case BPM -> formatNumber(value) + " BPM";
            case MISS -> formatNumber(value) + " miss";
            case SCORE, AR, CS, HP, OD -> formatNumber(value);
            case UR -> formatDouble(value);
            case MODS, RANK, ANY, TITLE, ARTIST, MAPPER, GENRE, LANGUAGE, TAG, TYPE, SOURCE,
                 NSFW, VIDEO, STORYBOARD, FULL_COMBO, REPLAY, CLIENT ->
                    throw new IllegalStateException("Text filter has no numeric value");
        };
    }

    private static String formatNumber(double value) {
        if (value == Math.rint(value)) {
            return String.format(Locale.ROOT, "%.0f", value);
        }
        return String.format(Locale.ROOT, "%s", value);
    }

    private static String formatDouble(double value) {
        final String format = "%.2f";
        return String.format(Locale.ROOT, format, value);
    }

    private static String formatDuration(double value) {
        long seconds = Math.round(value);
        return "%d:%02d".formatted(seconds / 60, seconds % 60);
    }

    private static List<String> allMetadataText(Score score, BeatmapExtended beatmap, Beatmapset beatmapset) {
        List<String> values = new ArrayList<>();

        if (beatmap == null) {
            beatmap = score.getBeatmap();
        }

        if (score.getBeatmap() != null) {
            values.add(score.getBeatmap().getVersion());
        }

        if (beatmapset == null) {
            beatmapset = score.getBeatmapset();
        }

        if (beatmapset != null) {
            values.add(beatmapset.getTitle());
            values.add(beatmapset.getTitleUnicode());
            values.add(beatmapset.getArtist());
            values.add(beatmapset.getArtistUnicode());
            values.add(beatmapset.getCreator());
            values.add(beatmapset.getSource());
            values.add(beatmapset.getTags());
            if (beatmapset.getGenre() != null) values.add(beatmapset.getGenre().getName());
            if (beatmapset.getLanguage() != null) values.add(beatmapset.getLanguage().getName());
            if (beatmapset.getPackTags() != null) values.addAll(beatmapset.getPackTags());
            if (beatmapset.getRelatedTags() != null) {
                beatmapset.getRelatedTags().forEach(tag -> {
                    values.add(tag.getName());
                    values.add(tag.getDescription());
                });
            }

            if (beatmap != null) {
                values.add(beatmap.getVersion());

                if (beatmap.getOwners() != null) {
                    values.addAll(beatmap.getOwners().stream().map(BeatmapExtended.Owner::getUsername).toList());
                }
            }
        }
        return values;
    }

    public boolean matches(Score score, Supplier<Beatmapset> beatmapsetSupplier, @Nullable FilterStatusCounter counter) {
        return matches(score, beatmapsetSupplier, counter, null);
    }

    public boolean matches(ScoreEntry entry, Supplier<Beatmapset> beatmapsetSupplier, FilterStatusCounter counter) {
        return matches(entry.getScore(), beatmapsetSupplier, counter, entry);
    }

    private boolean matches(Score score, Supplier<Beatmapset> beatmapsetSupplier,
                            @Nullable FilterStatusCounter counter, @Nullable ScoreEntry entry) {
        if (score == null) {
            return false;
        }
        if (field == Field.MODS) return compareMods(score.getMods());

        // Now we estimate UR from score statistics.
//        if (field == Field.UR && !replayPresent(score)) {
//            if (counter != null) {
//                counter.getFilteredForNoReplay().getAndIncrement();
//            }
//            return false;
//        }

        BeatmapExtended beatmap = score.getBeatmap();
        Beatmapset beatmapset = score.getBeatmapset();
        BeatmapSpecs diffSpec = null;
        BeatmapPatternAnalysis beatmapAnalysis = null;
        ReplayAnalyze analyze;
        Double ur = null;
        boolean estimatedUr = false;

        if (field == Field.LENGTH || field == Field.STAR || field == Field.TYPE || field == Field.UR) {
            try {
                if (beatmap == null || beatmap.getId() == null) {
                    if (field == Field.UR) {
                        ur = UrEstimator.estimateUr(score);
                        estimatedUr = true;
                        if (counter != null) {
                            counter.getNoReplay().getAndIncrement();
                        }
                    } else if (counter != null) {
                        counter.getError().getAndIncrement();
                    }
                } else {
                    final OsuBeatmap osuBeatmap = BeatmapParser.parseBeatmap(CacheService.getBeatmapPath(beatmap.getId()));
                    if (field == Field.UR) {
                        if (replayPresent(score)) {
                            final OsuReplay osuReplay = ReplayParser.parseReplay(replayProvider.apply(score.getId()));
                            analyze = ReplayAnalyzer.analyze(osuBeatmap, osuReplay);
                            ur = analyze.unstableRate();
                        } else {
                            ur = UrEstimator.estimateUr(score);
                            estimatedUr = true;
                            if (counter != null) {
                                counter.getNoReplay().getAndIncrement();
                            }
                        }
                    } else if (field == Field.TYPE) {
                        beatmapAnalysis = BeatmapPatternAnalyzer.analyze(osuBeatmap, BeatmapAnalyzer.calculateDifficulty(score));
                    } else {
                        diffSpec = BeatmapAnalyzer.calculateProperties(osuBeatmap, score.getMods());
                    }
                }
            } catch (Exception e) {
                LOG.error("Failed to get necessary files for score filter", e);
                if (field == Field.UR) {
                    ur = UrEstimator.estimateUr(score);
                    estimatedUr = true;
                }
                if (counter != null) {
                    counter.getError().getAndIncrement();
                }
            }
        }

        if (beatmapset != null && (field == Field.TAG || field == Field.ANY
                || (field == Field.GENRE && beatmapset.getGenre() == null)
                || (field == Field.LANGUAGE && beatmapset.getLanguage() == null))) {
            beatmapset = CacheService.getBeatmapsetJsonCache(beatmapset.getId()).orElseGet(beatmapsetSupplier);
        }

        boolean matched = switch (field) {
            case ACCURACY -> score.getAccuracy() != null && compare(score.getAccuracy());
            case COMBO -> score.getMaxCombo() != null && compare(score.getMaxCombo());
            case PP -> score.getPp() != null && compare(score.getPp());
            case LENGTH -> diffSpec != null && compare(diffSpec.length());
            case STAR -> diffSpec != null && compare(diffSpec.difficulty().starRating());
            case AR -> beatmap != null && beatmap.getAr() != null
                    && compare(BeatmapAnalyzer.calculateDifficulty(score).ar());
            case CS -> beatmap != null && beatmap.getCs() != null
                    && compare(BeatmapAnalyzer.calculateDifficulty(score).cs());
            case HP -> beatmap != null && beatmap.getDrain() != null
                    && compare(BeatmapAnalyzer.calculateDifficulty(score).hp());
            case OD -> beatmap != null && beatmap.getAccuracy() != null
                    && compare(BeatmapAnalyzer.calculateDifficulty(score).od());
            case BPM -> beatmap != null && beatmap.getBpm() != null
                    && compare(beatmap.getBpm() * ModSettings.clockRate(score.getMods()));
            case MISS -> score.getStatistics() != null && compare(score.getStatistics().getOrDefault("miss", 0L));
            case SCORE -> score.getTotalScore() != null && compare(score.getTotalScore());
            case UR -> ur != null && compare(ur);
            case RANK -> compareRank(score.getRank());
            case ANY -> compareText(allMetadataText(score, beatmap, beatmapset));
            case TITLE -> beatmapset != null
                    && compareText(beatmapset.getTitle(), beatmapset.getTitleUnicode());
            case ARTIST -> beatmapset != null
                    && compareText(beatmapset.getArtist(), beatmapset.getArtistUnicode());
            case MAPPER -> beatmapset != null && compareText(beatmapset.getCreator());
            case GENRE -> beatmapset != null && beatmapset.getGenre() != null
                    && compareText(beatmapset.getGenre().getName());
            case LANGUAGE -> beatmapset != null && beatmapset.getLanguage() != null
                    && compareText(beatmapset.getLanguage().getName());
            case NSFW -> beatmapset != null && compareBoolean(beatmapset.getNsfw());
            case VIDEO -> beatmapset != null && compareBoolean(beatmapset.getVideo());
            case STORYBOARD -> beatmapset != null && compareBoolean(beatmapset.getStoryboard());
            case REPLAY -> compareBoolean(replayPresent(score));
            case FULL_COMBO -> compareBoolean(score.getIsPerfectCombo());
            case TAG -> beatmapset != null && beatmapset.getTags() != null
                    && compareText(beatmapset.getTags());
            case TYPE -> beatmapAnalysis != null && compareType(beatmapAnalysis);
            case SOURCE -> beatmapset != null && compareText(beatmapset.getSource());
            case CLIENT -> compareClient(score);
            default -> throw new IllegalStateException("Unexpected value: " + field);
        };
        if (matched && entry != null) {
            String extra = null;
            if (field == Field.UR) {
                extra = "UR: %.2f".formatted(ur) + (estimatedUr ? "*" : "");
            } else if (field == Field.TYPE) {
                var primary = beatmapAnalysis.primaryType();
                extra = "%s: %d%%".formatted(primary.type().name(), (int) primary.percentage());
            }
            if (extra != null && !entry.getExtras().contains(extra)) entry.addExtra(extra);
        }
        return matched;
    }

    private boolean compareClient(Score score) {
        final boolean b = (Scores.isStable(score) && "STABLE".equalsIgnoreCase(textValues.stream().findFirst().orElseThrow()))
                || (!Scores.isStable(score) && "LAZER".equalsIgnoreCase(textValues.stream().findFirst().orElseThrow()));
        return switch (operator) {
            case EQUAL -> b;
            case NOT_EQUAL -> !b;
            default -> throw new IllegalStateException("Unexpected value: " + operator);
        };
    }

    private boolean compareType(BeatmapPatternAnalysis analysis) {
        Objects.requireNonNull(analysis);
        final String requiredType = textValues.stream().findFirst().orElseThrow();
        return switch (operator) {
            case EQUAL -> analysis.primaryType().type().name().equalsIgnoreCase(requiredType);
            case NOT_EQUAL -> !analysis.primaryType().type().name().equalsIgnoreCase(requiredType);
            case CONTAINS -> analysis.types()
                    .stream()
                    .filter(t -> t.percentage() > 10)
                    .anyMatch(t -> t.type().name().equalsIgnoreCase(requiredType));
            case NOT_CONTAINS -> analysis.types()
                    .stream()
                    .filter(t -> t.percentage() > 10)
                    .noneMatch(t -> t.type().name().equalsIgnoreCase(requiredType));
            default -> throw new IllegalStateException("Invalid operator for type filter");
        };
    }

    private boolean compare(double actual) {
        int comparison = Double.compare(actual, numericValue);
        return switch (operator) {
            case GREATER -> comparison > 0;
            case GREATER_OR_EQUAL -> comparison >= 0;
            case LESS -> comparison < 0;
            case LESS_OR_EQUAL -> comparison <= 0;
            case EQUAL -> comparison == 0;
            case NOT_EQUAL -> comparison != 0;
            case CONTAINS, NOT_CONTAINS -> throw new IllegalStateException("Text operator used for numeric filter");
        };
    }

    private boolean compareMods(List<Mod> scoreMods) {
        List<Mod> actual = scoreMods == null ? List.of() : scoreMods;
        List<Mod> requested = textValues.stream().flatMap(value -> ModSettings.parse(value).stream()).toList();
        boolean contains = requested.stream().allMatch(expected -> actual.stream().anyMatch(candidate -> {
            boolean acronym = expected.getAcronym().equals(candidate.getAcronym())
                    || ((operator == Operator.CONTAINS || operator == Operator.NOT_CONTAINS)
                    && (("DT".equals(expected.getAcronym()) && "NC".equals(candidate.getAcronym()))
                    || ("SD".equals(expected.getAcronym()) && "PF".equals(candidate.getAcronym()))));
            if (!acronym) return false;
            if (expected.getSettings() == null || expected.getSettings().isEmpty()) return true;
            return expected.getSettings().entrySet().stream().allMatch(setting -> {
                Object value = candidate.getSettings() == null ? null : candidate.getSettings().get(setting.getKey());
                if (value == null && "speed_change".equals(setting.getKey()))
                    value = ModSettings.clockRate(List.of(candidate));
                if (value instanceof Number number && setting.getValue() instanceof Number wanted)
                    return Double.compare(number.doubleValue(), wanted.doubleValue()) == 0;
                return Objects.equals(value, setting.getValue());
            });
        }));
        boolean exact = contains && actual.size() == requested.size();
        return switch (operator) {
            case CONTAINS -> contains;
            case NOT_CONTAINS -> !contains;
            case EQUAL -> exact;
            case NOT_EQUAL -> !exact;
            default -> throw new IllegalStateException("Numeric operator used for mods filter");
        };
    }

    private boolean compareRank(String actual) {
        if (actual == null) return false;
        Integer actualValue = rankValue(actual);
        return actualValue != null && compare(actualValue);
    }

    private boolean compareText(String actual) {
        return compareText(Collections.singletonList(actual));
    }

    private boolean compareText(String... actualValues) {
        return compareText(Arrays.asList(actualValues));
    }

    private boolean compareText(Collection<String> actualValues) {
        String expected = textValues.iterator().next().toLowerCase(Locale.ROOT);
        boolean matches = false;
        boolean present = false;
        for (String actual : actualValues) {
            if (actual == null) continue;
            present = true;
            String normalized = actual.toLowerCase(Locale.ROOT);
            if (regexValue != null) {
                matches |= regexValue.matcher(actual).find();
            } else if (operator == Operator.CONTAINS || operator == Operator.NOT_CONTAINS) {
                matches |= normalized.contains(expected);
            } else {
                matches |= normalized.equals(expected);
            }
        }
        if (!present) return false;
        return switch (operator) {
            case EQUAL, CONTAINS -> matches;
            case NOT_EQUAL, NOT_CONTAINS -> !matches;
            default -> throw new IllegalStateException("Numeric operator used for text filter");
        };
    }

    private boolean compareBoolean(Boolean actual) {
        if (actual == null) return false;
        boolean equal = actual == Boolean.parseBoolean(textValues.iterator().next());
        return (operator == Operator.EQUAL) == equal;
    }

    public enum Field {
        ACCURACY("Accuracy"),
        COMBO("Combo"),
        PP("PP"),
        LENGTH("Beatmap length"),
        STAR("Star rating"),
        CS("Circle Size"),
        AR("Approach Rate"),
        HP("HP Drain"),
        OD("Overall Difficulty"),
        BPM("BPM"),
        MISS("Misses"),
        SCORE("Score"),
        UR("Unstable Rate"),
        MODS("Mods"),
        RANK("Rank"),
        ANY("Any metadata"),
        TITLE("Title"),
        ARTIST("Artist"),
        MAPPER("Mapper"),
        GENRE("Genre"),
        LANGUAGE("Language"),
        TAG("Tag"),
        TYPE("Type"),
        SOURCE("Source"),
        NSFW("NSFW"),
        VIDEO("Video"),
        STORYBOARD("Storyboard"),
        REPLAY("Replay"),
        FULL_COMBO("Full combo"),
        CLIENT("Client");

        private final String label;

        Field(String label) {
            this.label = label;
        }

        static Field from(String value) {
            return switch (value.toLowerCase(Locale.ROOT)) {
                case "acc", "accuracy" -> ACCURACY;
                case "combo" -> COMBO;
                case "pp" -> PP;
                case "time", "length", "len" -> LENGTH;
                case "star", "stars", "sr" -> STAR;
                case "approachrate", "ar" -> AR;
                case "cs" -> CS;
                case "hp", "drain" -> HP;
                case "od" -> OD;
                case "bpm" -> BPM;
                case "miss", "misses" -> MISS;
                case "score" -> SCORE;
                case "ur" -> UR;
                case "mod", "mods" -> MODS;
                case "rank" -> RANK;
                case "any" -> ANY;
                case "title" -> TITLE;
                case "artist" -> ARTIST;
                case "mapper" -> MAPPER;
                case "genre" -> GENRE;
                case "language" -> LANGUAGE;
                case "source" -> SOURCE;
                case "tag" -> TAG;
                case "type" -> TYPE;
                case "nsfw" -> NSFW;
                case "video" -> VIDEO;
                case "storyboard" -> STORYBOARD;
                case "replay" -> REPLAY;
                case "fullcombo" -> FULL_COMBO;
                case "client" -> CLIENT;
                default -> throw new IllegalArgumentException("Unknown filter field: " + value);
            };
        }

        boolean isMetadataText() {
            return this == ANY || this == TITLE || this == ARTIST
                    || this == MAPPER || this == GENRE || this == LANGUAGE
                    || this == TAG || this == TYPE || this == SOURCE;
        }

        boolean isBoolean() {
            return this == NSFW || this == VIDEO || this == STORYBOARD || this == FULL_COMBO || this == REPLAY;
        }
    }

    private enum Operator {
        GREATER(">", ">"),
        GREATER_OR_EQUAL(">=", "≥"),
        LESS("<", "<"),
        LESS_OR_EQUAL("<=", "≤"),
        EQUAL("~", "="),
        NOT_EQUAL("!~", "≠"),
        CONTAINS("=", "contains"),
        NOT_CONTAINS("!=", "does not contain");

        private final String symbol;
        private final String display;

        Operator(String symbol, String display) {
            this.symbol = symbol;
            this.display = display;
        }

        static Operator from(String value) {
            for (Operator operator : values()) {
                if (operator.symbol.equals(value)) return operator;
            }
            throw new IllegalArgumentException("Unknown filter operator: " + value);
        }

        @SuppressWarnings("BooleanMethodIsAlwaysInverted")
        boolean isNumeric() {
            return this != CONTAINS && this != NOT_CONTAINS;
        }

        @SuppressWarnings("BooleanMethodIsAlwaysInverted")
        boolean isText() {
            return this == CONTAINS || this == NOT_CONTAINS || this == EQUAL || this == NOT_EQUAL;
        }
    }

    @Getter
    public static class FilterStatusCounter {
        private final AtomicInteger noReplay = new AtomicInteger(0);
        private final AtomicInteger error = new AtomicInteger(0);
    }
}
