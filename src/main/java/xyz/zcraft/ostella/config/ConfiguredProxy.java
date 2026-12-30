package xyz.zcraft.ostella.config;

import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.util.Objects;

public record ConfiguredProxy(
        boolean enabled,
        String host,
        Integer port
) {
    public ConfiguredProxy {
        if (enabled) {
            Objects.requireNonNull(host);
            Objects.requireNonNull(port);
        }
    }

    public static ConfiguredProxy none() {
        return new ConfiguredProxy(false, null, null);
    }

    public ProxySelector getProxy() {
        if (enabled) {
            return ProxySelector.of(new InetSocketAddress(host, port));
        } else {
            return ProxySelector.getDefault();
        }
    }
}
