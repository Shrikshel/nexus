package com.nexus.platform.ssh.dto;

import java.util.List;

/**
 * Report of failed SSH authentication attempts or active sessions.
 */
public record SshAuditReport(
        boolean success,
        String source,
        List<String> entries,
        String message
) {}
