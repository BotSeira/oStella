package xyz.zcraft.ostella.data.etx;

import com.google.gson.annotations.SerializedName;

public record EtxProfile(
        @SerializedName("osuUserId") String osuUserId,
        @SerializedName("duelRating") EtxDuelRating duelRating
) {
}