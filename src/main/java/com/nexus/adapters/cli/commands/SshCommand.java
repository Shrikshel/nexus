package com.nexus.adapters.cli.commands;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.nexus.adapters.cli.NexusCliRootCommand;
import com.nexus.platform.ssh.SshKeyManager;
import com.nexus.platform.ssh.dto.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;
import picocli.CommandLine.Spec;

import java.io.PrintWriter;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

/**
 * CLI command group for SSH key generation, host authorization, key inventory,
 * active SSH sessions, and failed login auditing.
 */
@Component
@Command(
    name = "ssh",
    description = "Manage SSH keys, host authorization, active sessions, and login audit",
    subcommands = {
        SshCommand.ListSubcommand.class,
        SshCommand.KeygenSubcommand.class,
        SshCommand.AuthorizeSubcommand.class,
        SshCommand.RemoveSubcommand.class,
        SshCommand.SessionsSubcommand.class,
        SshCommand.FailedSubcommand.class
    },
    mixinStandardHelpOptions = true
)
public class SshCommand implements Callable<Integer> {

    @Spec
    private CommandSpec spec;

    private final SshKeyManager sshKeyManager;
    private final ObjectMapper objectMapper;

    @Autowired
    public SshCommand(SshKeyManager sshKeyManager) {
        this(sshKeyManager, new ObjectMapper().registerModule(new JavaTimeModule()));
    }

    public SshCommand(SshKeyManager sshKeyManager, ObjectMapper objectMapper) {
        this.sshKeyManager = sshKeyManager;
        this.objectMapper = objectMapper;
    }

    public SshKeyManager getSshKeyManager() {
        return sshKeyManager;
    }

    public ObjectMapper getObjectMapper() {
        return objectMapper;
    }

    @Override
    public Integer call() {
        return renderList(spec, sshKeyManager, objectMapper);
    }

    private static boolean isJson(CommandSpec spec) {
        Object rootCmd = spec != null && spec.root() != null
                ? spec.root().commandLine().getCommand()
                : null;
        return rootCmd instanceof NexusCliRootCommand root && root.isJson();
    }

    private static PrintWriter out(CommandSpec spec) {
        return spec != null ? spec.commandLine().getOut() : new PrintWriter(System.out, true);
    }

    private static PrintWriter err(CommandSpec spec) {
        return spec != null ? spec.commandLine().getErr() : new PrintWriter(System.err, true);
    }

    private static void printJson(PrintWriter out, ObjectMapper mapper, Object value) {
        try {
            out.println(mapper.writerWithDefaultPrettyPrinter().writeValueAsString(value));
            out.flush();
        } catch (Exception e) {
            out.println("{\"error\": \"" + e.getMessage() + "\"}");
            out.flush();
        }
    }

    private static int renderList(CommandSpec spec, SshKeyManager manager, ObjectMapper mapper) {
        List<SshKeyInfo> keys = manager.listKeys();
        PrintWriter out = out(spec);

        if (isJson(spec)) {
            printJson(out, mapper, keys);
            return 0;
        }

        out.println("=== Nexus SSH Keys (~/.ssh) ===");
        if (keys.isEmpty()) {
            out.println("  No SSH keys found in " + manager.getSshDir());
            out.println("  Run 'nexus ssh keygen --authorize' to create and authorize a host key.");
            out.flush();
            return 0;
        }

        out.printf("%-24s %-9s %-22s %-18s %-8s %-10s%n",
                "NAME", "TYPE", "PURPOSE", "FINGERPRINT", "PRIVATE", "AUTHORIZED");
        out.println("-".repeat(96));
        for (SshKeyInfo k : keys) {
            String fp = k.fingerprint() != null && k.fingerprint().length() > 18
                    ? k.fingerprint().substring(0, 18) + "..."
                    : (k.fingerprint() != null ? k.fingerprint() : "-");
            String purpose = k.purpose() != null && k.purpose().length() > 20
                    ? k.purpose().substring(0, 17) + "..."
                    : (k.purpose() != null ? k.purpose() : "-");
            out.printf("%-24s %-9s %-22s %-18s %-8s %-10s%n",
                    k.name(),
                    k.type(),
                    purpose,
                    fp,
                    k.privateKeyPresent() ? "YES" : "NO",
                    k.authorizedLocally() ? "YES" : "NO");
        }
        out.flush();
        return 0;
    }

    // =========================================================================
    // 1. LIST SUBCOMMAND
    // =========================================================================
    @Component
    @Command(
        name = "list",
        aliases = {"ls"},
        description = "List tracked and local SSH keys with fingerprint and authorization status",
        mixinStandardHelpOptions = true
    )
    public static class ListSubcommand implements Callable<Integer> {
        @Spec
        private CommandSpec spec;

        @ParentCommand
        private SshCommand parent;

        @Override
        public Integer call() {
            return renderList(spec, parent.getSshKeyManager(), parent.getObjectMapper());
        }
    }

    // =========================================================================
    // 2. KEYGEN SUBCOMMAND
    // =========================================================================
    @Component
    @Command(
        name = "keygen",
        aliases = {"gen", "create"},
        description = "Generate an SSH key pair (default: ed25519, 100 KDF rounds) and optionally authorize it",
        mixinStandardHelpOptions = true
    )
    public static class KeygenSubcommand implements Callable<Integer> {
        @Spec
        private CommandSpec spec;

        @ParentCommand
        private SshCommand parent;

        @Parameters(index = "0", arity = "0..1", description = "Key name prefix (defaults to sanitized hostname)")
        private String name;

        @Option(names = {"-a", "--authorize"}, description = "Add the generated public key to ~/.ssh/authorized_keys")
        private boolean authorize;

        @Option(names = {"-p", "--purpose"}, description = "Purpose/tag for tracking in nexus ssh list")
        private String purpose;

        @Option(names = {"-t", "--type"}, defaultValue = "ed25519", description = "SSH key algorithm (default: ed25519)")
        private String type;

        @Option(names = {"--kdf"}, defaultValue = "100", description = "KDF rounds for key derivation (default: 100)")
        private int kdfRounds;

        @Option(names = {"--no-passphrase"}, description = "Generate key without prompting for a passphrase")
        private boolean noPassphrase;

        @Option(names = {"-f", "--force"}, description = "Overwrite existing key files if present")
        private boolean force;

        @Override
        public Integer call() {
            PrintWriter out = out(spec);
            PrintWriter err = err(spec);
            SshKeyManager manager = parent.getSshKeyManager();

            SshKeygenRequest req = new SshKeygenRequest(name, type, kdfRounds, authorize, purpose, noPassphrase, force);
            SshKeygenResult res = manager.generateKey(req);

            if (isJson(spec)) {
                printJson(res.success() ? out : err, parent.getObjectMapper(), res);
                return res.success() ? 0 : 1;
            }

            if (!res.success()) {
                err.println("Error: " + res.message());
                err.flush();
                return 1;
            }

            out.println("=== SSH Key Pair Generated ===");
            out.println("  Name:        " + res.keyName());
            out.println("  Type:        " + res.type() + " (KDF rounds: " + kdfRounds + ")");
            out.println("  Purpose:     " + res.purpose());
            out.println("  Fingerprint: " + res.fingerprint());
            out.println("  Private Key: " + res.privateKeyPath());
            out.println("  Public Key:  " + res.publicKeyPath());
            out.println();
            out.println("Public Key Content:");
            out.println("  " + res.publicKeyContent());

            if (res.authorizedLocally()) {
                out.println();
                out.println(res.alreadyAuthorized()
                        ? "Authorized:  Already present in " + manager.getAuthorizedKeysPath()
                        : "Authorized:  Added to " + manager.getAuthorizedKeysPath() + " (chmod 600)");
                out.println();
                out.println("Next Steps (from your LOCAL machine):");
                out.println("  scp " + res.username() + "@" + res.hostname() + ":" + res.privateKeyPath() + " ~/Downloads/");
                out.println("  chmod 600 ~/Downloads/" + res.keyName());
                out.println("  ssh -i ~/Downloads/" + res.keyName() + " " + res.username() + "@" + res.hostname());
                out.println();
                out.println("Security Cleanup (back on this host after downloading):");
                out.println("  nexus ssh rm " + res.keyName() + " --private-only");
            }
            out.flush();
            return 0;
        }
    }

    // =========================================================================
    // 3. AUTHORIZE SUBCOMMAND
    // =========================================================================
    @Component
    @Command(
        name = "authorize",
        aliases = {"auth"},
        description = "Idempotently add a public key string or .pub file to ~/.ssh/authorized_keys",
        mixinStandardHelpOptions = true
    )
    public static class AuthorizeSubcommand implements Callable<Integer> {
        @Spec
        private CommandSpec spec;

        @ParentCommand
        private SshCommand parent;

        @Parameters(index = "0", description = "Public key string or path to a .pub file")
        private String keyOrFile;

        @Option(names = {"-p", "--purpose"}, description = "Optional purpose/tag update for tracked keys")
        private String purpose;

        @Override
        public Integer call() {
            PrintWriter out = out(spec);
            PrintWriter err = err(spec);
            SshKeygenResult res = parent.getSshKeyManager().authorizePublicKey(keyOrFile, purpose);

            if (isJson(spec)) {
                printJson(res.success() ? out : err, parent.getObjectMapper(), res);
                return res.success() ? 0 : 1;
            }

            if (!res.success()) {
                err.println("Error: " + res.message());
                err.flush();
                return 1;
            }

            out.println(res.message());
            out.flush();
            return 0;
        }
    }

    // =========================================================================
    // 4. REMOVE SUBCOMMAND
    // =========================================================================
    @Component
    @Command(
        name = "rm",
        aliases = {"delete", "remove"},
        description = "Remove an SSH key pair (or only its private key) and optionally revoke from authorized_keys",
        mixinStandardHelpOptions = true
    )
    public static class RemoveSubcommand implements Callable<Integer> {
        @Spec
        private CommandSpec spec;

        @ParentCommand
        private SshCommand parent;

        @Parameters(index = "0", description = "Key name to remove (e.g. my-vm-ed25519)")
        private String name;

        @Option(names = {"--private-only"}, description = "Delete only the private key on disk, keeping .pub and tracking")
        private boolean privateOnly;

        @Option(names = {"--revoke"}, description = "Also remove the matching public key from ~/.ssh/authorized_keys")
        private boolean revoke;

        @Override
        public Integer call() {
            PrintWriter out = out(spec);
            PrintWriter err = err(spec);
            try {
                String result = parent.getSshKeyManager().removeKey(name, privateOnly, revoke);
                if (isJson(spec)) {
                    printJson(out, parent.getObjectMapper(), Map.of("success", true, "message", result));
                } else {
                    out.println(result);
                    out.flush();
                }
                return 0;
            } catch (Exception e) {
                if (isJson(spec)) {
                    printJson(err, parent.getObjectMapper(), Map.of("success", false, "message", e.getMessage()));
                } else {
                    err.println("Error: " + e.getMessage());
                    err.flush();
                }
                return 1;
            }
        }
    }

    // =========================================================================
    // 5. SESSIONS SUBCOMMAND
    // =========================================================================
    @Component
    @Command(
        name = "sessions",
        description = "Show active SSH login sessions on this host",
        mixinStandardHelpOptions = true
    )
    public static class SessionsSubcommand implements Callable<Integer> {
        @Spec
        private CommandSpec spec;

        @ParentCommand
        private SshCommand parent;

        @Override
        public Integer call() {
            PrintWriter out = out(spec);
            List<SshSessionInfo> sessions = parent.getSshKeyManager().getActiveSessions();

            if (isJson(spec)) {
                printJson(out, parent.getObjectMapper(), sessions);
                return 0;
            }

            out.println("=== Active SSH Sessions ===");
            if (sessions.isEmpty()) {
                out.println("  No active remote SSH sessions detected.");
                out.flush();
                return 0;
            }

            out.printf("%-16s %-10s %-20s %-24s%n", "USER", "TTY", "LOGIN TIME", "REMOTE HOST");
            out.println("-".repeat(72));
            for (SshSessionInfo s : sessions) {
                out.printf("%-16s %-10s %-20s %-24s%n", s.user(), s.tty(), s.loginTime(), s.remoteHost());
            }
            out.flush();
            return 0;
        }
    }

    // =========================================================================
    // 6. FAILED LOGINS SUBCOMMAND
    // =========================================================================
    @Component
    @Command(
        name = "failed",
        aliases = {"audit"},
        description = "Inspect recent failed SSH authentication attempts",
        mixinStandardHelpOptions = true
    )
    public static class FailedSubcommand implements Callable<Integer> {
        @Spec
        private CommandSpec spec;

        @ParentCommand
        private SshCommand parent;

        @Option(names = {"-n", "--limit"}, defaultValue = "20", description = "Maximum number of log entries to show (default: 20)")
        private int limit;

        @Override
        public Integer call() {
            PrintWriter out = out(spec);
            PrintWriter err = err(spec);
            SshAuditReport report = parent.getSshKeyManager().getFailedLogins(limit);

            if (isJson(spec)) {
                printJson(report.success() ? out : err, parent.getObjectMapper(), report);
                return report.success() ? 0 : 1;
            }

            out.println("=== Failed SSH Login Attempts (source: " + report.source() + ") ===");
            if (!report.success()) {
                err.println("  " + report.message());
                err.flush();
                return 1;
            }
            if (report.entries().isEmpty()) {
                out.println("  " + report.message());
            } else {
                for (String entry : report.entries()) {
                    out.println("  " + entry);
                }
            }
            out.flush();
            return 0;
        }
    }
}
