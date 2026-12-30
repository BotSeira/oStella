package xyz.zcraft.ostella.util;

import xyz.zcraft.osu.model.ModSettings;
import xyz.zcraft.osu.parser.data.beatmap.BeatmapSpecs;

public class DiffSpecs {
    public static String getDiffColor(BeatmapSpecs diffSpec) {
        return Colors.getBeatmapDiffColor(diffSpec.difficulty().starRating());
    }

    public static String getDiffColorReadable(BeatmapSpecs diffSpec) {
        return Colors.getBeatmapDiffColor(Math.clamp(diffSpec.difficulty().starRating(), 0, 6.5));
    }

    public static String getDiffTextColor(BeatmapSpecs diffSpec) {
        return Colors.getBeatmapDiffTextColor(diffSpec.difficulty().starRating());
    }

    public static boolean isModded(BeatmapSpecs diffSpec) {
        return !ModSettings.format(diffSpec.mods()).isEmpty();
    }

    public static String getLengthStr(BeatmapSpecs diffSpec) {
        final double length = diffSpec.length();
        return String.format("%01d", (int) (length / 60)) + ":" + String.format("%02d", (int) (length % 60));
    }

    public static String getTotalLengthStr(BeatmapSpecs diffSpec) {
        final double totalLength = diffSpec.totalLength();
        return String.format("%01d", (int) (totalLength / 60)) + ":" + String.format("%02d", (int) (totalLength % 60));
    }

    public static String getDiffChangeStr(double diff) {
        if (diff < 0.1 && diff > -0.1) return "~0.00";
        else if (diff > 0) return "▲" + "%.2f".formatted(diff);
        else return "▼" + "%.2f".formatted(-diff);
    }

    public static String getIntDiffChangeStr(double diff) {
        if (diff < 0.1 && diff > -0.1) return "~0";
        else if (diff > 0) return "▲" + (int) diff;
        else return "▼" + (int) (-diff);
    }

    public static String getDiffChangeClassSuffix(double diff) {
        if (diff < 0.1 && diff > -0.1) return "-same";
        else if (diff > 0) return "-up";
        else return "-down";
    }

    public static String getODString(BeatmapSpecs diffSpec) {
        return "±" + String.format("%.2f", diffSpec.attributes().getPerfectWindow()) + "ms";
    }

    public static String getHPString(BeatmapSpecs diffSpec) {
        final double hp = diffSpec.attributes().hp();
        if (hp <= 4) return "awa";
        else if (hp <= 8) return "owo";
        else return "qwq";
    }

    public static String getARString(BeatmapSpecs diffSpec) {
        final double ar = diffSpec.attributes().ar();
        if (ar < 5) {
            return (int) (1200 + 120 * (5 - ar)) + "ms";
        } else if (ar == 5) {
            return "1200ms";
        } else {
            return (int) (1200 - 150 * (ar - 5)) + "ms";
        }
    }

    public static String getCSString(BeatmapSpecs diffSpec) {
        final double cs = diffSpec.attributes().cs();
        return (int) (54.4 - 4.48 * cs) + "px";
    }
}
