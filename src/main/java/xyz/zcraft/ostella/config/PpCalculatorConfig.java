package xyz.zcraft.ostella.config;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;

public record PpCalculatorConfig(
        int id,
        String name,
        String description,
        String date,
        String commit,
        String path,
        String cmd
) {
    public PpCalculatorConfig {
        if (id < 0 || name == null || name.isBlank() || description == null
                || date == null || !date.matches("[0-9]{8}")
                || commit == null || !commit.matches("[0-9a-fA-F]{40}")) {
            throw new IllegalArgumentException("Invalid PP calculator metadata for " + name);
        }
        LocalDate.parse(date, DateTimeFormatter.BASIC_ISO_DATE);
    }
}
