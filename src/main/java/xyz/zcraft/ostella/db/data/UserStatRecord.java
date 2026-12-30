package xyz.zcraft.ostella.db.data;

import xyz.zcraft.osu.model.User;
import xyz.zcraft.osu.model.UserExtended;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;

public record UserStatRecord(
        long userId,
        double pp,
        long globalRank,
        double accuracy,
        long playCount,
        long playTime,
        long rankedScore,
        long totalScore,
        long totalHits,
        int recordedAt,
        long updatedAt
) {
    public final static UserStatRecord INVALID = new UserStatRecord(
            0, 0.0, 0, 0.0, 0, 0, 0, 0, 0, 0, 0
    );

    public UserStatRecord(
            long userId, double pp, long globalRank,
            double accuracy, long playCount, long playTime, long rankedScore, long totalScore, long totalHits,
            long updatedAt
    ) {
        final LocalDate date = LocalDate.ofInstant(Instant.ofEpochMilli(updatedAt), ZoneId.systemDefault());
        int dateInt = getDateInt(date);
        this(userId, pp, globalRank, accuracy, playCount, playTime, rankedScore, totalScore, totalHits, dateInt, updatedAt);
    }

    public static UserStatRecord from(User user) {
        if (user == null || user.getId() <= 0) return INVALID;
        User.Statistics statistics = null;

        if (user instanceof UserExtended userExtended) {
            statistics = userExtended.getStatistics();
        }

        if (user.getStatisticsRulesets() != null && user.getStatisticsRulesets().getOsu() != null) {
            statistics = user.getStatisticsRulesets().getOsu();
        }

        if (statistics == null || statistics.getPp() == null || statistics.getGlobalRank() == null) {
            return INVALID;
        }

        final LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));

        int dateInt = getDateInt(today);

        return new UserStatRecord(
                user.getId(),
                statistics.getPp(),
                statistics.getGlobalRank(),
                statistics.getAccuracy() == null ? 0 : statistics.getAccuracy(),
                statistics.getPlayCount() == null ? 0 : statistics.getPlayCount(),
                statistics.getPlayTime() == null ? 0 : statistics.getPlayTime(),
                statistics.getRankedScore() == null ? 0 : statistics.getRankedScore(),
                statistics.getTotalScore() == null ? 0 : statistics.getTotalScore(),
                statistics.getTotalHits() == null ? 0 : statistics.getTotalHits(),
                dateInt,
                System.currentTimeMillis()
        );
    }

    public static int getDateInt(LocalDate date) {
        return date.getYear() * 10000 + date.getMonthValue() * 100 + date.getDayOfMonth();
    }

    public boolean valid() {
        return userId > 0 && globalRank > 0 && Double.isFinite(pp) && pp > 0;
    }
}
