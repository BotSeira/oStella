package xyz.zcraft.ostella.data.score;

public record ScoreCategoryTotals<T extends Number>(T ranked, T unranked, T local) {
}
