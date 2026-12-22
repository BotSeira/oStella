package xyz.zcraft.ostella.db;

import xyz.zcraft.ostella.db.data.UserStatRecord;

import java.sql.*;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;

public class UserStatisticsStore {
    public static void createTablesIfNeeded(Connection connection) throws Exception {
        String userStatSql = """
                CREATE TABLE IF NOT EXISTS user_statistics_osu (
                    user_id BIGINT NOT NULL,
                    pp REAL NOT NULL,
                    global_rank BIGINT NOT NULL,
                    accuracy REAL NOT NULL,
                    play_count BIGINT NOT NULL,
                    play_time BIGINT NOT NULL,
                    ranked_score BIGINT NOT NULL,
                    total_score BIGINT NOT NULL,
                    total_hits BIGINT NOT NULL,
                    updated_at INTEGER NOT NULL,
                
                    PRIMARY KEY (user_id)
                );
                """;

        String userHistorySql = """
                CREATE TABLE IF NOT EXISTS user_statistics_history_osu (
                    user_id BIGINT NOT NULL,
                    pp REAL NOT NULL,
                    global_rank BIGINT NOT NULL,
                    accuracy REAL NOT NULL,
                    play_count BIGINT NOT NULL,
                    play_time BIGINT NOT NULL,
                    ranked_score BIGINT NOT NULL,
                    total_score BIGINT NOT NULL,
                    total_hits BIGINT NOT NULL,
                    recorded_at INTEGER NOT NULL,
                    updated_at BIGINT NOT NULL,
                
                    PRIMARY KEY (user_id, recorded_at)
                );
                """;
        try (Statement statement = connection.createStatement()) {
            statement.execute(userStatSql);
            statement.execute(userHistorySql);
        }

        for (String table : List.of(
                "user_statistics_osu",
                "user_statistics_history_osu"
        )) {
            SqliteDatabase.ensureColumn(
                    connection,
                    table, "ranked_score", "BIGINT", true, 0
            );
        }
    }

    public static List<Long> getSampleUidsByAge(Duration age) {
        SqliteDatabase.ensureInitialized();
        final long limit = System.currentTimeMillis() - age.toMillis();
        String sql = """
                        SELECT user_id
                        FROM user_statistics_osu
                        WHERE updated_at < ?;
                """;
        List<Long> ids = new LinkedList<>();
        try (Connection connection = SqliteDatabase.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, limit);
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    ids.add(resultSet.getLong("user_id"));
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to query group members", e);
        }
        return ids;
    }

    public static void updateStat(UserStatRecord record) {
        if (record != null && record.valid()) updateStats(List.of(record));
    }

    public static void updateStats(List<UserStatRecord> records) {
        String sql = """
                INSERT INTO user_statistics_osu(user_id, pp, global_rank, accuracy, play_count, play_time, ranked_score, total_score, total_hits, updated_at)
                VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(user_id) DO UPDATE SET
                    pp = excluded.pp,
                    global_rank = excluded.global_rank,
                    accuracy = excluded.accuracy,
                    play_count = excluded.play_count,
                    play_time = excluded.play_time,
                    ranked_score = excluded.ranked_score,
                    total_score = excluded.total_score,
                    total_hits = excluded.total_hits,
                    updated_at = excluded.updated_at
                WHERE excluded.updated_at >= user_statistics_osu.updated_at
                """;

        try (var conn = SqliteDatabase.getConnection();
             var statement = conn.prepareStatement(sql)) {
            conn.setAutoCommit(false);
            try {
                for (var record : records) {
                    if (record == null || !record.valid()) continue;
                    statement.setLong(1, record.userId());
                    statement.setDouble(2, record.pp());
                    statement.setLong(3, record.globalRank());
                    statement.setDouble(4, record.accuracy());
                    statement.setLong(5, record.playCount());
                    statement.setLong(6, record.playTime());
                    statement.setLong(7, record.rankedScore());
                    statement.setLong(8, record.totalScore());
                    statement.setLong(9, record.totalHits());
                    statement.setLong(10, record.updatedAt());
                    statement.addBatch();
                }

                statement.executeBatch();
                conn.commit();
            } catch (SQLException e) {
                conn.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }

    public static Set<UserStatRecord> getRecordsAroundPp(Double pp) {
        if ((pp == null || !Double.isFinite(pp) || pp <= 0))
            throw new IllegalArgumentException("PP must be a positive number");
        String sqlUpper = """
                SELECT * FROM user_statistics_osu
                WHERE pp >= ?
                ORDER BY pp
                LIMIT 2
                """;

        String sqlLower = """
                SELECT * FROM user_statistics_osu
                WHERE pp < ?
                ORDER BY pp DESC
                LIMIT 2
                """;

        final Set<UserStatRecord> records = new HashSet<>();

        try (var conn = SqliteDatabase.getConnection();
             var upper = conn.prepareStatement(sqlUpper);
             var lower = conn.prepareStatement(sqlLower)) {
            conn.setAutoCommit(false);
            upper.setDouble(1, pp);
            lower.setDouble(1, pp);

            var upperResult = upper.executeQuery();
            while (upperResult.next()) {
                records.add(new UserStatRecord(
                        upperResult.getLong("user_id"),
                        upperResult.getDouble("pp"),
                        upperResult.getLong("global_rank"),
                        upperResult.getDouble("accuracy"),
                        upperResult.getLong("play_count"),
                        upperResult.getLong("play_time"),
                        upperResult.getLong("ranked_score"),
                        upperResult.getLong("total_score"),
                        upperResult.getLong("total_hits"),
                        upperResult.getLong("updated_at")
                ));
            }

            var lowerResult = lower.executeQuery();
            while (lowerResult.next()) {
                records.add(new UserStatRecord(
                        lowerResult.getLong("user_id"),
                        lowerResult.getDouble("pp"),
                        lowerResult.getLong("global_rank"),
                        lowerResult.getDouble("accuracy"),
                        lowerResult.getLong("play_count"),
                        lowerResult.getLong("play_time"),
                        lowerResult.getLong("ranked_score"),
                        lowerResult.getLong("total_score"),
                        lowerResult.getLong("total_hits"),
                        lowerResult.getLong("updated_at")
                ));
            }
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }

        return records;
    }

    public static Set<UserStatRecord> getRecordsAroundRank(Long rank) {
        if ((rank == null || rank <= 0))
            throw new IllegalArgumentException("Rank must be a positive number");
        String sqlUpper = """
                SELECT * FROM user_statistics_osu
                WHERE global_rank <= ?
                GROUP BY global_rank
                HAVING updated_at = MAX(updated_at)
                ORDER BY global_rank DESC
                LIMIT 2
                """;

        String sqlLower = """
                SELECT * FROM user_statistics_osu
                WHERE global_rank >= ?
                GROUP BY global_rank
                HAVING updated_at = MAX(updated_at)
                ORDER BY global_rank
                LIMIT 2
                """;

        final Set<UserStatRecord> records = new HashSet<>();

        try (var conn = SqliteDatabase.getConnection();
             var upper = conn.prepareStatement(sqlUpper);
             var lower = conn.prepareStatement(sqlLower)) {
            conn.setAutoCommit(false);
            upper.setLong(1, rank);
            lower.setLong(1, rank);

            var upperResult = upper.executeQuery();
            while (upperResult.next()) {
                records.add(new UserStatRecord(
                        upperResult.getLong("user_id"),
                        upperResult.getDouble("pp"),
                        upperResult.getLong("global_rank"),
                        upperResult.getDouble("accuracy"),
                        upperResult.getLong("play_count"),
                        upperResult.getLong("play_time"),
                        upperResult.getLong("ranked_score"),
                        upperResult.getLong("total_score"),
                        upperResult.getLong("total_hits"),
                        upperResult.getLong("updated_at")
                ));
            }

            var lowerResult = lower.executeQuery();
            while (lowerResult.next()) {
                records.add(new UserStatRecord(
                        lowerResult.getLong("user_id"),
                        lowerResult.getDouble("pp"),
                        lowerResult.getLong("global_rank"),
                        lowerResult.getDouble("accuracy"),
                        lowerResult.getLong("play_count"),
                        lowerResult.getLong("play_time"),
                        lowerResult.getLong("ranked_score"),
                        lowerResult.getLong("total_score"),
                        lowerResult.getLong("total_hits"),
                        lowerResult.getLong("updated_at")
                ));
            }
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }

        return records;
    }

    public static void recordHistory(UserStatRecord history) {
        if (history != null && history.valid()) recordHistories(List.of(history));
    }

    public static void recordHistories(List<UserStatRecord> histories) {
        String sql = """
                INSERT INTO user_statistics_history_osu
                    (user_id, pp, global_rank, accuracy, play_count, play_time, ranked_score, total_score, total_hits, recorded_at, updated_at)
                VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(user_id, recorded_at) DO NOTHING
                """;

        try (var conn = SqliteDatabase.getConnection();
             var statement = conn.prepareStatement(sql)) {
            conn.setAutoCommit(false);
            try {
                for (var record : histories) {
                    if (record == null || !record.valid()) continue;
                    statement.setLong(1, record.userId());
                    statement.setDouble(2, record.pp());
                    statement.setLong(3, record.globalRank());
                    statement.setDouble(4, record.accuracy());
                    statement.setLong(5, record.playCount());
                    statement.setLong(6, record.playTime());
                    statement.setLong(7, record.rankedScore());
                    statement.setLong(8, record.totalScore());
                    statement.setLong(9, record.totalHits());
                    statement.setInt(10, record.recordedAt());
                    statement.setLong(11, record.updatedAt());
                    statement.addBatch();
                }

                statement.executeBatch();
                conn.commit();
            } catch (SQLException e) {
                conn.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }

    public static List<UserStatRecord> getUserHistory(long userId, int days) {
        if (days < 0) {
            throw new IllegalArgumentException();
        }

        final LocalDate endDate = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        final LocalDate startDate = endDate.minusDays(days);

        final int end = UserStatRecord.getDateInt(endDate);
        final int start = UserStatRecord.getDateInt(startDate);

        LinkedList<UserStatRecord> history = new LinkedList<>();

        String sql = """
                SELECT * FROM user_statistics_history_osu
                WHERE user_id = ?
                AND recorded_at BETWEEN ? AND ?
                """;
        try (var conn = SqliteDatabase.getConnection();
             var stmt = conn.prepareStatement(sql)) {
            stmt.setLong(1, userId);
            stmt.setInt(2, start);
            stmt.setLong(3, end);

            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    history.add(new UserStatRecord(
                            rs.getLong("user_id"),
                            rs.getDouble("pp"),
                            rs.getLong("global_rank"),
                            rs.getDouble("accuracy"),
                            rs.getLong("play_count"),
                            rs.getLong("play_time"),
                            rs.getLong("ranked_score"),
                            rs.getLong("total_score"),
                            rs.getLong("total_hits"),
                            rs.getInt("recorded_at"),
                            rs.getLong("updated_at")
                    ));
                }
            }

            history.sort(Comparator.comparingInt(UserStatRecord::recordedAt).reversed());

            return history;
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }
}
