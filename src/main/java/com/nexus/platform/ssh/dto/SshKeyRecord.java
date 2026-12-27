package com.nexus.platform.ssh.dto;

import java.time.Instant;

/**
 * Persistent metadata record for an SSH key tracked by Nexus in ~/.nexus/data/ssh-keys.json.
 */
public record SshKeyRecord(
        String name,
        String type,
        String purpose,
        String fingerprint,
        String publicKeyPath,
        String privateKeyPath,
        boolean authorizedLocally,
        Instant createdAt
) {}
