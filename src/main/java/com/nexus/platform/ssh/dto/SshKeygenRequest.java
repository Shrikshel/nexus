package com.nexus.platform.ssh.dto;

/**
 * Request parameters for generating an SSH key pair.
 */
public record SshKeygenRequest(
        String name,
        String type,
        int kdfRounds,
        boolean authorize,
        String purpose,
        boolean noPassphrase,
        boolean force
) {}
