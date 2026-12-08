package com.harcor.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class UpstreamSecretConfigTest {
    private static final String TARGET_URL_FILE_PROPERTY = "target.url.file";
    private static final String AUTHKEY_FILE_PROPERTY = "target.authkey.file";

    @TempDir
    Path tempDir;

    private String previousTargetUrlFile;
    private String previousAuthkeyFile;

    @BeforeEach
    void rememberSystemProperties() {
        previousTargetUrlFile = System.getProperty(TARGET_URL_FILE_PROPERTY);
        previousAuthkeyFile = System.getProperty(AUTHKEY_FILE_PROPERTY);
    }

    @AfterEach
    void restoreSystemProperties() {
        restoreProperty(TARGET_URL_FILE_PROPERTY, previousTargetUrlFile);
        restoreProperty(AUTHKEY_FILE_PROPERTY, previousAuthkeyFile);
    }

    @Test
    void readsTargetUrlAndPreEncodedBasicCredentialFromSystemPropertyFiles() throws IOException {
        Path targetUrl = tempDir.resolve("target-url");
        Path authkey = tempDir.resolve("authkey");
        Files.writeString(targetUrl, "https://fusion.example.internal:8983/ \n");
        Files.writeString(authkey, "dXNlcjpwYXNz\n");
        setProperty(TARGET_URL_FILE_PROPERTY, targetUrl.toString());
        setProperty(AUTHKEY_FILE_PROPERTY, authkey.toString());

        App.Config config = App.Config.fromEnvironment(false);

        assertEquals("https://fusion.example.internal:8983", config.targetBaseUrl());
        assertEquals("Basic dXNlcjpwYXNz", config.basicAuthHeaderValue);
        assertTrue(config.hasBasicAuth());
    }

    @Test
    void rejectsAuthkeyFileThatIsNotABasicCredential() throws IOException {
        Path targetUrl = tempDir.resolve("target-url");
        Path authkey = tempDir.resolve("authkey");
        Files.writeString(targetUrl, "https://fusion.example.internal:8983");
        Files.writeString(authkey, "not-base64");
        setProperty(TARGET_URL_FILE_PROPERTY, targetUrl.toString());
        setProperty(AUTHKEY_FILE_PROPERTY, authkey.toString());

        IllegalStateException error = assertThrows(
                IllegalStateException.class,
                () -> App.Config.fromEnvironment(false));

        assertTrue(error.getMessage().contains("target.authkey.file"));
    }

    private void setProperty(String name, String value) {
        System.setProperty(name, value);
    }

    private static void restoreProperty(String name, String value) {
        if (value == null) {
            System.clearProperty(name);
        } else {
            System.setProperty(name, value);
        }
    }
}
