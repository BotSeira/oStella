package xyz.zcraft.ostella.api;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import xyz.zcraft.ostella.config.ConfiguredProxy;
import xyz.zcraft.ostella.data.etx.EtxProfile;
import xyz.zcraft.ostella.exception.ApiException;
import xyz.zcraft.ostella.network.ErrorCode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

public class EtxApi {
    private static final Logger LOG = LogManager.getLogger(EtxApi.class);
    private static final String BASE_URL = "https://elitebotix.eliteronix.de/elitebotix/api";
    private static final Gson GSON = new Gson();
    private static HttpClient client = HttpClient.newBuilder().build();

    public static void setProxy(ConfiguredProxy proxy) {
        if (client != null && !client.isTerminated()) {
            try {
                client.close();
            } catch (Exception e) {
                LOG.error("Error closing old HTTP client", e);
            }
        }

        client = HttpClient.newBuilder().proxy(proxy.getProxy()).build();
    }

    private static HttpRequest.Builder newRequestBuilder(String endpoint) {
        return HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + endpoint))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json");
    }

    public static EtxProfile getEtxProfile(long userId) {
        LOG.debug("Getting ETX for user {}", userId);
        try {
            final var request = newRequestBuilder("/player-duelrating?u=" + userId)
                    .header("Accept", "application/json")
                    .GET()
                    .build();

            final HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 404) {
                return null;
            }

            if (response.statusCode() >= 400) {
                throw new ApiException(
                        ErrorCode.USER_FETCH_FAILED,
                        "ETX API returned status " + response.statusCode() + " for user " + userId
                );
            }

            JsonObject json = JsonParser.parseString(response.body()).getAsJsonObject();
            return GSON.fromJson(json, EtxProfile.class);
        } catch (IOException | InterruptedException e) {
            throw new ApiException(ErrorCode.USER_FETCH_FAILED, "Network failed to get ETX for " + userId, e);
        }
    }
}
