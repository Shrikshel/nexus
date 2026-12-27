package com.nexus.platform.ssh;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.nexus.platform.ssh.dto.SshKeyInfo;
import com.nexus.platform.ssh.dto.SshKeygenRequest;
import com.nexus.platform.ssh.dto.SshKeygenResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SshKeyManagerTest {

    @TempDir
    Path tempHome;

    private String originalUserHome;
    private SshKeyManager manager;

    @BeforeEach
    void setUp() {
        originalUserHome = System.getProperty("user.home");
        System.setProperty("user.home", tempHome.toString());
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        manager = new SshKeyManager(mapper);
    }

    @AfterEach
    void tearDown() {
        if (originalUserHome != null) {
            System.setProperty("user.home", originalUserHome);
        }
    }

    @Test
    @DisplayName("Sanitizes key names consistently")
    void testSanitizeName() {
        assertThat(manager.sanitizeName("My-Server_01.local")).isEqualTo("my-server_01.local");
        assertThat(manager.sanitizeName("GitHub Key!@#")).isEqualTo("githubkey");
        assertThat(manager.sanitizeName("   ")).isEqualTo("nexus-key");
    }

    @Test
    @DisplayName("Generates keypair with --authorize, prevents duplicate authorized_keys, and tracks in list")
    void testKeygenWithAuthorizeAndList() throws Exception {
        SshKeygenRequest req = new SshKeygenRequest("vm-box", "ed25519", 100, true, "Proxmox VM", true, false);
        SshKeygenResult res = manager.generateKey(req);

        assertThat(res.success()).isTrue();
        assertThat(res.keyName()).isEqualTo("vm-box-ed25519");
        assertThat(res.authorizedLocally()).isTrue();
        assertThat(res.alreadyAuthorized()).isFalse();
        assertThat(res.purpose()).isEqualTo("Proxmox VM");
        assertThat(res.fingerprint()).startsWith("SHA256:");
        assertThat(Files.exists(Path.of(res.privateKeyPath()))).isTrue();
        assertThat(Files.exists(Path.of(res.publicKeyPath()))).isTrue();

        // Re-authorizing the same key is idempotent (no duplicate line in authorized_keys)
        SshKeygenResult secondAuth = manager.authorizePublicKey(res.publicKeyPath(), "Proxmox VM");
        assertThat(secondAuth.success()).isTrue();
        assertThat(secondAuth.alreadyAuthorized()).isTrue();
        List<String> authLines = Files.readAllLines(manager.getAuthorizedKeysPath());
        assertThat(authLines).hasSize(1);

        // Listed in nexus ssh list
        List<SshKeyInfo> keys = manager.listKeys();
        assertThat(keys).hasSize(1);
        assertThat(keys.get(0).name()).isEqualTo("vm-box-ed25519");
        assertThat(keys.get(0).purpose()).isEqualTo("Proxmox VM");
        assertThat(keys.get(0).privateKeyPresent()).isTrue();
        assertThat(keys.get(0).authorizedLocally()).isTrue();
        assertThat(keys.get(0).tracked()).isTrue();
    }

    @Test
    @DisplayName("Generates client key without adding to authorized_keys, then removes private key only")
    void testClientKeyAndPrivateOnlyRemoval() throws Exception {
        SshKeygenRequest req = new SshKeygenRequest("github", "ed25519", 100, false, "GitHub personal", true, false);
        SshKeygenResult res = manager.generateKey(req);

        assertThat(res.success()).isTrue();
        assertThat(res.authorizedLocally()).isFalse();
        assertThat(Files.exists(manager.getAuthorizedKeysPath())).isFalse();

        // Delete private key only
        String msg = manager.removeKey("github-ed25519", true, false);
        assertThat(msg).contains("deleted private key");
        assertThat(Files.exists(Path.of(res.privateKeyPath()))).isFalse();
        assertThat(Files.exists(Path.of(res.publicKeyPath()))).isTrue();

        List<SshKeyInfo> keys = manager.listKeys();
        assertThat(keys).hasSize(1);
        assertThat(keys.get(0).privateKeyPresent()).isFalse();
        assertThat(keys.get(0).publicKeyPresent()).isTrue();
    }

    @Test
    @DisplayName("Refuses overwrite unless force=true, and supports --revoke on removal")
    void testForceOverwriteAndRevoke() throws Exception {
        manager.generateKey(new SshKeygenRequest("node1", "ed25519", 100, true, "Node 1", true, false));

        SshKeygenResult blocked = manager.generateKey(
                new SshKeygenRequest("node1", "ed25519", 100, true, "Node 1", true, false)
        );
        assertThat(blocked.success()).isFalse();
        assertThat(blocked.message()).contains("already exist");

        SshKeygenResult forced = manager.generateKey(
                new SshKeygenRequest("node1", "ed25519", 100, true, "Node 1 v2", true, true)
        );
        assertThat(forced.success()).isTrue();

        String rmMsg = manager.removeKey("node1-ed25519", false, true);
        assertThat(rmMsg).contains("revoked from authorized_keys");
        assertThat(manager.listKeys()).isEmpty();
        assertThat(Files.readAllLines(manager.getAuthorizedKeysPath())).isEmpty();
    }
}
