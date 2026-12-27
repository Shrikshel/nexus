package com.nexus.platform.ssh.dto;

/**
 * Result of an SSH key generation operation.
 */
public record SshKeygenResult(
        boolean success,
        String keyName,
        String type,
        String privateKeyPath,
        String publicKeyPath,
        String publicKeyContent,
        String fingerprint,
        boolean authorizedLocally,
        boolean alreadyAuthorized,
        String purpose,
        String hostname,
        String username,
        String message
) {}
