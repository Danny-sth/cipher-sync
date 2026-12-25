package com.vaultsync.crypto;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The vectors the plugin is held to as well: what one side writes, the other must open. */
class VaultCryptoTest {

    private final JsonNode vectors = read();

    @Test
    void writesAndOpensTheBlobsOfTheVectors() {
        assertThat(vectors.get("blobs")).isNotEmpty();
        for (JsonNode v : vectors.get("blobs")) {
            String path = v.get("path").asText();
            byte[] plain = hex(v.get("plaintextHex"));
            byte[] blob = hex(v.get("blobHex"));
            assertThat(VaultCrypto.encryptBlob(key(v), path, plain)).as(path).isEqualTo(blob);
            assertThat(VaultCrypto.decryptBlob(key(v), path, blob)).as(path).isEqualTo(plain);
        }
    }

    @Test
    void writesAndOpensThePathsOfTheVectors() {
        assertThat(vectors.get("paths")).isNotEmpty();
        for (JsonNode v : vectors.get("paths")) {
            String path = v.get("path").asText();
            assertThat(VaultCrypto.encryptPath(key(v), path)).isEqualTo(v.get("encrypted").asText());
            assertThat(VaultCrypto.decryptPath(key(v), v.get("encrypted").asText())).isEqualTo(path);
        }
    }

    /** The expected values come from src/crypto/VaultCrypto.ts; see test/vectors.test.ts. */
    @Test
    void signsAsThePluginDoes() {
        JsonNode v = vectors.get("signatures");
        assertThat(VaultCrypto.deletionProof(key(v), v.get("path").asText(), v.get("hash").asText())).isEqualTo(v.get("deletionProof").asText());
        assertThat(VaultCrypto.versionMac(key(v), v.get("path").asText(), v.get("hash").asText(), v.get("version").asLong())).isEqualTo(v.get("versionMac").asText());
    }

    @Test
    void refusesAnotherKeyAnotherPathAndATamperedBlob() {
        byte[] key = new byte[32];
        byte[] other = new byte[32];
        other[0] = 1;
        byte[] blob = VaultCrypto.encryptBlob(key, "a.md", "text".getBytes(StandardCharsets.UTF_8));
        String path = VaultCrypto.encryptPath(key, "a.md");
        byte[] tampered = blob.clone();
        tampered[blob.length - 1] ^= 1;

        assertUndecryptable(() -> VaultCrypto.decryptBlob(other, "a.md", blob));
        assertUndecryptable(() -> VaultCrypto.decryptBlob(key, "b.md", blob));
        assertUndecryptable(() -> VaultCrypto.decryptBlob(key, "a.md", tampered));
        assertUndecryptable(() -> VaultCrypto.decryptBlob(key, "a.md", "plain text of a file".getBytes(StandardCharsets.UTF_8)));
        assertUndecryptable(() -> VaultCrypto.decryptPath(other, path));
        assertUndecryptable(() -> VaultCrypto.decryptPath(key, "Plain/Name.md"));
        assertUndecryptable(() -> VaultCrypto.decryptPath(key, "89999-abc"));
    }

    private static void assertUndecryptable(org.assertj.core.api.ThrowableAssert.ThrowingCallable work) {
        assertThatThrownBy(work).isInstanceOf(VaultCrypto.UndecryptableException.class);
    }

    private byte[] key(JsonNode vector) {
        return hex(vectors.get("keys").get(vector.get("key").asInt()).get("keyHex"));
    }

    private static byte[] hex(JsonNode node) {
        return HexFormat.of().parseHex(node.asText());
    }

    private static JsonNode read() {
        try {
            return new ObjectMapper().readTree(Path.of("../test/vectors/crypto-v1.json").toFile());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
