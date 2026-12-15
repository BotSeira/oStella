package xyz.zcraft.ostella;

import org.junit.jupiter.api.Test;
import xyz.zcraft.ostella.config.AppConfig;
import xyz.zcraft.ostella.config.ConfigLoader;
import xyz.zcraft.ostella.service.PpCalculatorService;

import java.io.IOException;

public class ProfileCalculationTest {
    @Test
    public void test() throws IOException, InterruptedException {
        if (!ConfigLoader.configExists()) {
            System.out.println("Config file doesn't exist, skipping");
            return;
        }

        final AppConfig appConfig = ConfigLoader.loadConfig();

        if (appConfig.ppCalculators().isEmpty()) {
            System.out.println("No calculators configured, skipping");
            return;
        }

        try (var calculator = new PpCalculatorService(appConfig.ppCalculators().getFirst(), appConfig.osu())) {
            calculator.calculateProfile(21445688);
        }
    }
}
