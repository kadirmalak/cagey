package io.github.kadirmalak.cagey.transport;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * The bridge script bundled with the plugin, and where it goes in a container. The path carries a hash
 * of the content, so a container that has a file at the path has this exact version.
 */
public record BridgeScript(String containerPath, byte[] content) {

    // Copied from bridge/cagey_bridge.py by the Gradle build.
    private static final String RESOURCE = "/bridge/cagey_bridge.py";

    public static BridgeScript bundled() {
        try (InputStream in = BridgeScript.class.getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("The plugin is missing its bridge script " + RESOURCE);
            }
            return of(in.readAllBytes());
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    public static BridgeScript of(byte[] content) {
        return new BridgeScript("/tmp/cagey-bridge-" + version(content) + ".py", content);
    }

    private static String version(byte[] content) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(content);
            return HexFormat.of().formatHex(digest).substring(0, 12);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is unavailable", ex);
        }
    }
}
