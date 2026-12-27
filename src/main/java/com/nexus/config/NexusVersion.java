package com.nexus.config;

import java.io.InputStream;
import java.util.Properties;

/**
 * Single source of truth for the Nexus application version, resolved at build time
 * from Maven's generated META-INF/build-info.properties (with JAR manifest fallback).
 */
public final class NexusVersion {

    private static final String VERSION = resolveVersion();

    private NexusVersion() {
    }

    public static String get() {
        return VERSION;
    }

    private static String resolveVersion() {
        try (InputStream in = NexusVersion.class.getResourceAsStream("/META-INF/build-info.properties")) {
            if (in != null) {
                Properties props = new Properties();
                props.load(in);
                String v = props.getProperty("build.version");
                if (v != null && !v.isBlank()) {
                    return v.trim();
                }
            }
        } catch (Exception ignored) {
        }

        Package pkg = NexusVersion.class.getPackage();
        if (pkg != null && pkg.getImplementationVersion() != null && !pkg.getImplementationVersion().isBlank()) {
            return pkg.getImplementationVersion().trim();
        }
        return "dev";
    }
}
