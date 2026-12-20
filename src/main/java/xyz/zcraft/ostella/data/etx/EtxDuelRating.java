package xyz.zcraft.ostella.data.etx;

import com.google.gson.annotations.SerializedName;

public record EtxDuelRating(
        @SerializedName("osuDuelStarRating") Double overall,
        @SerializedName("osuNoModDuelStarRating") Double noMod,
        @SerializedName("osuNoModDuelStarRatingLimited") boolean noModLimited,
        @SerializedName("osuHiddenDuelStarRating") Double hidden,
        @SerializedName("osuHiddenDuelStarRatingLimited") boolean hiddenLimited,
        @SerializedName("osuHardRockDuelStarRating") Double hardRock,
        @SerializedName("osuHardRockDuelStarRatingLimited") boolean hardRockLimited,
        @SerializedName("osuDoubleTimeDuelStarRating") Double doubleTime,
        @SerializedName("osuDoubleTimeDuelStarRatingLimited") boolean doubleTimeLimited,
        @SerializedName("osuFreeModDuelStarRating") Double freeMod,
        @SerializedName("osuFreeModDuelStarRatingLimited") boolean freeModLimited,
        @SerializedName("osuDuelOutdated") boolean outdated,
        @SerializedName("osuDuelProvisional") boolean provisional,
        @SerializedName("updatedAt") String updatedAt
) {
}
