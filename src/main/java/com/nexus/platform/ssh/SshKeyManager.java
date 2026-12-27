package com.nexus.platform.ssh;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.nexus.platform.ssh.dto.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Manages SSH key generation, host authorization, key tracking (~/.nexus/data/ssh-keys.json),
 * active SSH session inspection, and failed login auditing.
 */
@Component
public class SshKeyManager {

    private static final Logger log = LoggerFactory.getLogger(SshKeyManager.class);
    private static final Pattern SSH_PUBKEY_PATTERN = Pattern.compile(
            "^(ssh-ed25519|ssh-rsa|ecdsa-sha2-nistp\\d+|sk-ssh-ed25519@openssh\\.com|sk-ecdsa-sha2-nistp256@openssh\\.com)\\s+([A-Za-z0-9+/=]+)(?:\\s+(.*))?$"
    );
    private static final Pattern WHO_REMOTE_PATTERN = Pattern.compile("\\(([^)]+)\\)\\s*$");

    private final ObjectMapper objectMapper;

    @Autowired
    public SshKeyManager() {
        this(new ObjectMapper().registerModule(new JavaTimeModule()));
    }

    public SshKeyManager(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public Path getSshDir() {
        return Path.of(System.getProperty("user.home", "."), ".ssh");
    }

    public Path getAuthorizedKeysPath() {
        return getSshDir().resolve("authorized_keys");
    }

    public Path getRegistryPath() {
        return Path.of(System.getProperty("user.home", "."), ".nexus", "data", "ssh-keys.json");
    }

    /**
     * Sanitizes a hostname or key label to lowercase alphanumeric, '-', '.', and '_'.
     */
    public String sanitizeName(String raw) {
        if (raw == null || raw.isBlank()) {
            return "nexus-key";
        }
        String sanitized = raw.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._-]", "");
        return sanitized.isBlank() ? "nexus-key" : sanitized;
    }

    public String resolveHostname() {
        try {
            String host = InetAddress.getLocalHost().getHostName();
            if (host != null && !host.isBlank()) {
                return sanitizeName(host);
            }
        } catch (Exception ignored) {
        }
        return "localhost";
    }

    /**
     * Generates an SSH key pair, optionally authorizes it locally, and tracks it in ssh-keys.json.
     */
    public SshKeygenResult generateKey(SshKeygenRequest request) {
        String type = (request.type() == null || request.type().isBlank()) ? "ed25519" : request.type().trim().toLowerCase(Locale.ROOT);
        int kdfRounds = request.kdfRounds() > 0 ? request.kdfRounds() : 100;
        String hostname = resolveHostname();
        String username = System.getProperty("user.name", "user");

        String baseName = (request.name() == null || request.name().isBlank())
                ? hostname
                : sanitizeName(request.name());
        String keyName = baseName.endsWith("-" + type) ? baseName : baseName + "-" + type;

        Path sshDir = getSshDir();
        Path privateKeyPath = sshDir.resolve(keyName);
        Path publicKeyPath = sshDir.resolve(keyName + ".pub");

        try {
            ensureSshDirectory(sshDir);

            boolean exists = Files.exists(privateKeyPath) || Files.exists(publicKeyPath);
            if (exists && !request.force()) {
                return new SshKeygenResult(false, keyName, type, privateKeyPath.toString(), publicKeyPath.toString(),
                        null, null, false, false, request.purpose(), hostname, username,
                        "Key files already exist (" + privateKeyPath + "). Use -f/--force to overwrite.");
            }
            if (exists) {
                if (Files.exists(publicKeyPath)) {
                    String oldBlob = extractBlob(safeReadString(publicKeyPath));
                    if (oldBlob != null) {
                        revokeBlobFromAuthorizedKeys(oldBlob);
                    }
                }
                Files.deleteIfExists(privateKeyPath);
                Files.deleteIfExists(publicKeyPath);
            }

            List<String> cmd = new ArrayList<>();
            cmd.add("ssh-keygen");
            cmd.add("-t");
            cmd.add(type);
            cmd.add("-a");
            cmd.add(String.valueOf(kdfRounds));
            cmd.add("-f");
            cmd.add(privateKeyPath.toString());
            if (request.noPassphrase()) {
                cmd.add("-N");
                cmd.add("");
            }

            ProcessBuilder pb = new ProcessBuilder(cmd);
            if (request.noPassphrase()) {
                pb.redirectErrorStream(true);
            } else {
                pb.inheritIO();
            }

            Process proc = pb.start();
            StringBuilder procOut = new StringBuilder();
            if (request.noPassphrase()) {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream()))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        procOut.append(line).append('\n');
                    }
                }
            }

            boolean finished = proc.waitFor(60, TimeUnit.SECONDS);
            if (!finished || proc.exitValue() != 0 || !Files.exists(publicKeyPath)) {
                return new SshKeygenResult(false, keyName, type, privateKeyPath.toString(), publicKeyPath.toString(),
                        null, null, false, false, request.purpose(), hostname, username,
                        "ssh-keygen failed or was aborted" + (procOut.length() > 0 ? ": " + procOut.toString().trim() : "."));
            }

            setPosixPermissions(privateKeyPath, "rw-------");
            setPosixPermissions(publicKeyPath, "rw-r--r--");

            String pubContent = Files.readString(publicKeyPath).trim();
            String fingerprint = readFingerprint(publicKeyPath);

            boolean authorizedLocally = false;
            boolean alreadyAuthorized = false;
            if (request.authorize()) {
                AuthorizeOutcome outcome = authorizeKeyContent(pubContent);
                authorizedLocally = outcome.authorized();
                alreadyAuthorized = outcome.alreadyPresent();
            } else {
                authorizedLocally = isKeyAuthorized(pubContent);
            }

            String purpose = (request.purpose() != null && !request.purpose().isBlank())
                    ? request.purpose().trim()
                    : (request.authorize() ? "Host / VM login" : "Client key");

            SshKeyRecord record = new SshKeyRecord(
                    keyName, type, purpose, fingerprint,
                    publicKeyPath.toString(), privateKeyPath.toString(),
                    authorizedLocally, Instant.now()
            );
            upsertRecord(record);

            return new SshKeygenResult(
                    true, keyName, type,
                    privateKeyPath.toString(), publicKeyPath.toString(), pubContent,
                    fingerprint, authorizedLocally, alreadyAuthorized,
                    purpose, hostname, username,
                    "SSH key pair '" + keyName + "' generated successfully."
            );
        } catch (Exception e) {
            log.error("Failed to generate SSH key {}: {}", keyName, e.getMessage(), e);
            return new SshKeygenResult(false, keyName, type, privateKeyPath.toString(), publicKeyPath.toString(),
                    null, null, false, false, request.purpose(), hostname, username,
                    "Failed to generate SSH key: " + e.getMessage());
        }
    }

    /**
     * Authorizes a public key (either a file path or raw public key string) in ~/.ssh/authorized_keys.
     */
    public SshKeygenResult authorizePublicKey(String keyOrFile, String purpose) {
        String hostname = resolveHostname();
        String username = System.getProperty("user.name", "user");

        if (keyOrFile == null || keyOrFile.isBlank()) {
            return new SshKeygenResult(false, null, null, null, null, null, null, false, false,
                    purpose, hostname, username, "Public key string or .pub file path is required.");
        }

        try {
            String pubContent;
            Path maybeFile = Path.of(keyOrFile.trim());
            if (Files.exists(maybeFile) && Files.isRegularFile(maybeFile)) {
                pubContent = Files.readString(maybeFile).trim();
            } else {
                pubContent = keyOrFile.trim();
            }

            Matcher m = SSH_PUBKEY_PATTERN.matcher(pubContent);
            if (!m.matches()) {
                return new SshKeygenResult(false, null, null, null, null, null, null, false, false,
                        purpose, hostname, username, "Input does not appear to be a valid SSH public key.");
            }

            ensureSshDirectory(getSshDir());
            AuthorizeOutcome outcome = authorizeKeyContent(pubContent);

            String blob = m.group(2);
            markAuthorizedByBlob(blob, purpose);

            String msg = outcome.alreadyPresent()
                    ? "Public key is already present in " + getAuthorizedKeysPath()
                    : "Public key added to " + getAuthorizedKeysPath();

            return new SshKeygenResult(true, null, m.group(1), null, getAuthorizedKeysPath().toString(),
                    pubContent, null, true, outcome.alreadyPresent(), purpose, hostname, username, msg);
        } catch (Exception e) {
            return new SshKeygenResult(false, null, null, null, null, null, null, false, false,
                    purpose, hostname, username, "Failed to authorize public key: " + e.getMessage());
        }
    }

    /**
     * Lists all tracked keys and any untracked *.pub keys in ~/.ssh, enriched with authorized_keys status.
     */
    public List<SshKeyInfo> listKeys() {
        Map<String, SshKeyRecord> recordsByName = new LinkedHashMap<>();
        for (SshKeyRecord rec : loadRecords()) {
            recordsByName.put(rec.name(), rec);
        }

        Set<String> authorizedBlobs = loadAuthorizedBlobs();
        Map<String, SshKeyInfo> merged = new LinkedHashMap<>();

        Path sshDir = getSshDir();
        if (Files.isDirectory(sshDir)) {
            try (Stream<Path> files = Files.list(sshDir)) {
                List<Path> pubFiles = files
                        .filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith(".pub"))
                        .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                        .toList();

                for (Path pubPath : pubFiles) {
                    String pubFileName = pubPath.getFileName().toString();
                    String name = pubFileName.substring(0, pubFileName.length() - 4);
                    Path privPath = sshDir.resolve(name);
                    boolean privExists = Files.exists(privPath);

                    String pubContent = safeReadString(pubPath);
                    String blob = extractBlob(pubContent);
                    boolean isAuth = blob != null && authorizedBlobs.contains(blob);

                    SshKeyRecord rec = recordsByName.remove(name);
                    String type = rec != null && rec.type() != null ? rec.type() : detectKeyType(pubContent);
                    String fp = rec != null && rec.fingerprint() != null ? rec.fingerprint() : readFingerprint(pubPath);
                    String purpose = rec != null ? rec.purpose() : "-";
                    Instant createdAt = rec != null ? rec.createdAt() : null;

                    merged.put(name, new SshKeyInfo(
                            name, type, fp, purpose,
                            privExists, true, isAuth, rec != null,
                            pubPath.toString(), privPath.toString(), createdAt
                    ));
                }
            } catch (IOException e) {
                log.warn("Failed to scan {}: {}", sshDir, e.getMessage());
            }
        }

        // Include tracked records whose .pub might have been removed
        for (SshKeyRecord rec : recordsByName.values()) {
            Path privPath = rec.privateKeyPath() != null ? Path.of(rec.privateKeyPath()) : sshDir.resolve(rec.name());
            Path pubPath = rec.publicKeyPath() != null ? Path.of(rec.publicKeyPath()) : sshDir.resolve(rec.name() + ".pub");
            merged.put(rec.name(), new SshKeyInfo(
                    rec.name(), rec.type(), rec.fingerprint(), rec.purpose(),
                    Files.exists(privPath), Files.exists(pubPath), rec.authorizedLocally(), true,
                    pubPath.toString(), privPath.toString(), rec.createdAt()
            ));
        }

        return new ArrayList<>(merged.values());
    }

    /**
     * Removes a key pair (or only its private key) and optionally revokes it from authorized_keys.
     */
    public String removeKey(String name, boolean privateOnly, boolean revoke) throws IOException {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Key name is required.");
        }

        String cleanName = name.endsWith(".pub") ? name.substring(0, name.length() - 4) : name;
        Path sshDir = getSshDir();
        Path privPath = sshDir.resolve(cleanName);
        Path pubPath = sshDir.resolve(cleanName + ".pub");

        List<String> actions = new ArrayList<>();

        if (revoke && Files.exists(pubPath)) {
            String blob = extractBlob(safeReadString(pubPath));
            if (blob != null && revokeBlobFromAuthorizedKeys(blob)) {
                actions.add("revoked from authorized_keys");
            }
        }

        if (Files.deleteIfExists(privPath)) {
            actions.add("deleted private key (" + privPath + ")");
        }

        if (!privateOnly) {
            if (Files.deleteIfExists(pubPath)) {
                actions.add("deleted public key (" + pubPath + ")");
            }
            List<SshKeyRecord> records = loadRecords();
            if (records.removeIf(r -> r.name().equals(cleanName))) {
                saveRecords(records);
                actions.add("removed from Nexus registry");
            }
        } else if (revoke) {
            List<SshKeyRecord> records = loadRecords();
            boolean changed = false;
            for (int i = 0; i < records.size(); i++) {
                SshKeyRecord r = records.get(i);
                if (r.name().equals(cleanName) && r.authorizedLocally()) {
                    records.set(i, new SshKeyRecord(
                            r.name(), r.type(), r.purpose(), r.fingerprint(),
                            r.publicKeyPath(), r.privateKeyPath(), false, r.createdAt()
                    ));
                    changed = true;
                }
            }
            if (changed) {
                saveRecords(records);
            }
        }

        if (actions.isEmpty()) {
            return "No matching key files found for '" + cleanName + "'.";
        }
        return "Key '" + cleanName + "': " + String.join(", ", actions) + ".";
    }

    /**
     * Lists active SSH login sessions using `who`.
     */
    public List<SshSessionInfo> getActiveSessions() {
        List<SshSessionInfo> sessions = new ArrayList<>();
        try {
            Process proc = new ProcessBuilder("who").redirectErrorStream(true).start();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream()))) {
                String line;
                while ((line = br.readLine()) != null) {
                    Matcher remoteMatcher = WHO_REMOTE_PATTERN.matcher(line);
                    if (!remoteMatcher.find()) {
                        continue;
                    }
                    String remoteHost = remoteMatcher.group(1).trim();
                    // Filter out local X11/Wayland displays like (:0) or (tty1)
                    if (remoteHost.startsWith(":") || remoteHost.startsWith("tty")) {
                        continue;
                    }
                    String prefix = line.substring(0, remoteMatcher.start()).trim();
                    String[] parts = prefix.split("\\s+", 3);
                    String user = parts.length > 0 ? parts[0] : "unknown";
                    String tty = parts.length > 1 ? parts[1] : "-";
                    String loginTime = parts.length > 2 ? parts[2] : "-";
                    sessions.add(new SshSessionInfo(user, tty, loginTime, remoteHost));
                }
            }
            proc.waitFor(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.debug("Failed to query active SSH sessions via who: {}", e.getMessage());
        }
        return sessions;
    }

    /**
     * Audits recent failed SSH authentication attempts from journalctl or auth logs.
     */
    public SshAuditReport getFailedLogins(int limit) {
        int maxEntries = limit > 0 ? limit : 20;
        List<String> matches = new ArrayList<>();

        // Try journalctl first (systemd Linux)
        try {
            Process proc = new ProcessBuilder("journalctl", "-u", "ssh", "-u", "sshd", "-n", "300", "--no-pager")
                    .redirectErrorStream(true)
                    .start();
            List<String> lines = new ArrayList<>();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream()))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (isFailedSshLine(line)) {
                        lines.add(line);
                    }
                }
            }
            boolean done = proc.waitFor(5, TimeUnit.SECONDS);
            if (done && proc.exitValue() == 0) {
                int start = Math.max(0, lines.size() - maxEntries);
                matches.addAll(lines.subList(start, lines.size()));
                return new SshAuditReport(true, "journalctl (ssh/sshd)", matches,
                        matches.isEmpty() ? "No recent failed SSH login attempts found." : null);
            }
        } catch (Exception ignored) {
        }

        // Fallback to /var/log/auth.log or /var/log/secure
        for (Path logPath : List.of(Path.of("/var/log/auth.log"), Path.of("/var/log/secure"))) {
            if (Files.isReadable(logPath)) {
                try {
                    List<String> lines = Files.readAllLines(logPath);
                    List<String> filtered = lines.stream().filter(this::isFailedSshLine).toList();
                    int start = Math.max(0, filtered.size() - maxEntries);
                    matches.addAll(filtered.subList(start, filtered.size()));
                    return new SshAuditReport(true, logPath.toString(), matches,
                            matches.isEmpty() ? "No recent failed SSH login attempts found." : null);
                } catch (Exception e) {
                    return new SshAuditReport(false, logPath.toString(), matches,
                            "Unable to read " + logPath + ": " + e.getMessage());
                }
            }
        }

        return new SshAuditReport(false, "none", matches,
                "SSH auth logs unavailable (try running with sudo or check journalctl/auth.log permissions).");
    }

    private boolean isFailedSshLine(String line) {
        String lower = line.toLowerCase(Locale.ROOT);
        return lower.contains("sshd") && (
                lower.contains("failed password")
                        || lower.contains("invalid user")
                        || lower.contains("authentication failure")
                        || lower.contains("failed publickey")
                        || lower.contains("maximum authentication attempts")
        );
    }

    private record AuthorizeOutcome(boolean authorized, boolean alreadyPresent) {}

    private AuthorizeOutcome authorizeKeyContent(String pubContent) throws IOException {
        Path authKeys = getAuthorizedKeysPath();
        String newBlob = extractBlob(pubContent);
        if (newBlob != null && loadAuthorizedBlobs().contains(newBlob)) {
            return new AuthorizeOutcome(true, true);
        }

        String lineToWrite = pubContent.endsWith("\n") ? pubContent : pubContent + "\n";
        if (Files.exists(authKeys)) {
            String existing = Files.readString(authKeys);
            if (!existing.isEmpty() && !existing.endsWith("\n")) {
                lineToWrite = "\n" + lineToWrite;
            }
        }
        Files.writeString(authKeys, lineToWrite, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        setPosixPermissions(authKeys, "rw-------");
        return new AuthorizeOutcome(true, false);
    }

    private boolean isKeyAuthorized(String pubContent) {
        String blob = extractBlob(pubContent);
        return blob != null && loadAuthorizedBlobs().contains(blob);
    }

    private Set<String> loadAuthorizedBlobs() {
        Set<String> blobs = new HashSet<>();
        Path authKeys = getAuthorizedKeysPath();
        if (!Files.exists(authKeys)) {
            return blobs;
        }
        try {
            for (String line : Files.readAllLines(authKeys)) {
                String blob = extractBlob(line);
                if (blob != null) {
                    blobs.add(blob);
                }
            }
        } catch (IOException ignored) {
        }
        return blobs;
    }

    private boolean revokeBlobFromAuthorizedKeys(String targetBlob) throws IOException {
        Path authKeys = getAuthorizedKeysPath();
        if (!Files.exists(authKeys)) {
            return false;
        }
        List<String> lines = Files.readAllLines(authKeys);
        List<String> kept = new ArrayList<>();
        boolean removed = false;
        for (String line : lines) {
            String blob = extractBlob(line);
            if (targetBlob.equals(blob)) {
                removed = true;
            } else {
                kept.add(line);
            }
        }
        if (removed) {
            Files.write(authKeys, kept);
            setPosixPermissions(authKeys, "rw-------");
        }
        return removed;
    }

    private void markAuthorizedByBlob(String blob, String purpose) {
        List<SshKeyRecord> records = loadRecords();
        boolean changed = false;
        for (int i = 0; i < records.size(); i++) {
            SshKeyRecord r = records.get(i);
            if (r.publicKeyPath() != null) {
                String recBlob = extractBlob(safeReadString(Path.of(r.publicKeyPath())));
                if (blob.equals(recBlob)) {
                    String nextPurpose = (purpose != null && !purpose.isBlank()) ? purpose.trim() : r.purpose();
                    records.set(i, new SshKeyRecord(
                            r.name(), r.type(), nextPurpose, r.fingerprint(),
                            r.publicKeyPath(), r.privateKeyPath(), true, r.createdAt()
                    ));
                    changed = true;
                }
            }
        }
        if (changed) {
            try {
                saveRecords(records);
            } catch (IOException e) {
                log.warn("Failed to update ssh-keys.json: {}", e.getMessage());
            }
        }
    }

    private String extractBlob(String pubLine) {
        if (pubLine == null) return null;
        String trimmed = pubLine.trim();
        if (trimmed.isEmpty() || trimmed.startsWith("#")) return null;
        Matcher m = SSH_PUBKEY_PATTERN.matcher(trimmed);
        return m.matches() ? m.group(2) : null;
    }

    private String detectKeyType(String pubLine) {
        if (pubLine == null) return "unknown";
        String trimmed = pubLine.trim();
        if (trimmed.startsWith("ssh-ed25519")) return "ed25519";
        if (trimmed.startsWith("ssh-rsa")) return "rsa";
        if (trimmed.startsWith("ecdsa-")) return "ecdsa";
        if (trimmed.startsWith("sk-")) return "sk";
        return "unknown";
    }

    private String readFingerprint(Path pubPath) {
        try {
            Process proc = new ProcessBuilder("ssh-keygen", "-lf", pubPath.toString())
                    .redirectErrorStream(true)
                    .start();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream()))) {
                String line = br.readLine();
                if (proc.waitFor(5, TimeUnit.SECONDS) && proc.exitValue() == 0 && line != null) {
                    String[] parts = line.trim().split("\\s+");
                    if (parts.length >= 2) {
                        return parts[1];
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return "-";
    }

    private void ensureSshDirectory(Path sshDir) throws IOException {
        if (!Files.exists(sshDir)) {
            Files.createDirectories(sshDir);
        }
        setPosixPermissions(sshDir, "rwx------");
    }

    private void setPosixPermissions(Path path, String perms) {
        try {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(perms));
        } catch (Exception ignored) {
        }
    }

    private String safeReadString(Path path) {
        try {
            return Files.exists(path) ? Files.readString(path) : null;
        } catch (IOException e) {
            return null;
        }
    }

    private List<SshKeyRecord> loadRecords() {
        Path registry = getRegistryPath();
        if (!Files.exists(registry)) {
            return new ArrayList<>();
        }
        try {
            return new ArrayList<>(objectMapper.readValue(registry.toFile(), new TypeReference<>() {}));
        } catch (Exception e) {
            log.warn("Failed to read {}: {}", registry, e.getMessage());
            return new ArrayList<>();
        }
    }

    private void upsertRecord(SshKeyRecord record) throws IOException {
        List<SshKeyRecord> records = loadRecords();
        records.removeIf(r -> r.name().equals(record.name()));
        records.add(record);
        saveRecords(records);
    }

    private void saveRecords(List<SshKeyRecord> records) throws IOException {
        Path registry = getRegistryPath();
        if (registry.getParent() != null) {
            Files.createDirectories(registry.getParent());
        }
        objectMapper.writerWithDefaultPrettyPrinter().writeValue(registry.toFile(), records);
    }
}
