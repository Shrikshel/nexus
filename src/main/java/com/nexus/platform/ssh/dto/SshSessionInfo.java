package com.nexus.platform.ssh.dto;

/**
 * Represents an active SSH login session on the host.
 */
public record SshSessionInfo(
        String user,
        String tty,
        String loginTime,
        String remoteHost
) {}
