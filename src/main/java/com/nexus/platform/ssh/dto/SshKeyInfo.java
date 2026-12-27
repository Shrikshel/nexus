package com.nexus.platform.ssh.dto;

import java.time.Instant;

/**
 * Combined view of an SSH key on disk (~/.ssh) enriched with Nexus tracking metadata.
 */
public record SshKeyInfo(
        String name,
        String type,
        String fingerprint,
        String purpose,
        boolean privateKeyPresent,
        boolean publicKeyPresent,
        boolean authorizedLocally,
        boolean tracked,
        String publicKeyPath,
        String privateKeyPath,
        Instant createdAt
) {}
