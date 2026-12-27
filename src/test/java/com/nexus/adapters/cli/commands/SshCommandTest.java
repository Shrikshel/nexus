package com.nexus.adapters.cli.commands;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.nexus.adapters.cli.NexusCliRootCommand;
import com.nexus.platform.ssh.SshKeyManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class SshCommandTest {

    @TempDir
    Path tempHome;

    private String originalUserHome;
    private CommandLine commandLine;
    private StringWriter outWriter;
    private StringWriter errWriter;

    @BeforeEach
    void setUp() {
        originalUserHome = System.getProperty("user.home");
        System.setProperty("user.home", tempHome.toString());

        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        SshKeyManager manager = new SshKeyManager(mapper);
        SshCommand sshCommand = new SshCommand(manager, mapper);
        commandLine = new CommandLine(sshCommand);

        outWriter = new StringWriter();
        errWriter = new StringWriter();
        commandLine.setOut(new PrintWriter(outWriter));
        commandLine.setErr(new PrintWriter(errWriter));
    }

    @AfterEach
    void tearDown() {
        if (originalUserHome != null) {
            System.setProperty("user.home", originalUserHome);
        }
    }

    @Test
    @DisplayName("SshCommand is registered in NexusCliRootCommand")
    void testRegisteredInRootCommand() {
        CommandLine.Command annotation = NexusCliRootCommand.class.getAnnotation(CommandLine.Command.class);
        assertThat(annotation.subcommands()).contains(SshCommand.class);
    }

    @Test
    @DisplayName("keygen --authorize generates key, authorizes it, and prints scp instructions; list shows purpose")
    void testKeygenAuthorizeAndList() {
        int genCode = commandLine.execute("keygen", "testvm", "--authorize", "--purpose", "Lab VM", "--no-passphrase");
        assertThat(genCode).isEqualTo(0);
        String genOut = outWriter.toString();
        assertThat(genOut).contains("testvm-ed25519");
        assertThat(genOut).contains("Lab VM");
        assertThat(genOut).contains("scp ");
        assertThat(genOut).contains("chmod 600");
        assertThat(genOut).contains("nexus ssh rm testvm-ed25519 --private-only");

        outWriter.getBuffer().setLength(0);
        int listCode = commandLine.execute("list");
        assertThat(listCode).isEqualTo(0);
        assertThat(outWriter.toString()).contains("testvm-ed25519");
        assertThat(outWriter.toString()).contains("Lab VM");
        assertThat(outWriter.toString()).contains("YES");
    }

    @Test
    @DisplayName("sessions subcommand executes cleanly")
    void testSessionsSubcommand() {
        int exitCode = commandLine.execute("sessions");
        assertThat(exitCode).isEqualTo(0);
        assertThat(outWriter.toString()).contains("Active SSH Sessions");
    }
}
