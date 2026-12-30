package xyz.zcraft.ostella;

import com.google.gson.GsonBuilder;
import org.junit.jupiter.api.Test;
import xyz.zcraft.ostella.api.EtxApi;
import xyz.zcraft.ostella.config.ConfiguredProxy;
import xyz.zcraft.ostella.data.etx.EtxProfile;

public class EtxTest {
    @Test
    void getEtx() {
        EtxApi.setProxy(new ConfiguredProxy(true, "127.0.0.1", 7897));
        final EtxProfile etxProfile = EtxApi.getEtxProfile(21445688);
        System.out.println(new GsonBuilder().setPrettyPrinting().create().toJson(etxProfile));
    }
}
