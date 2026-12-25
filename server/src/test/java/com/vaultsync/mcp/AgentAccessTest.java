package com.vaultsync.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vaultsync.crypto.VaultCrypto;
import com.vaultsync.repository.FileRepository;
import com.vaultsync.repository.TombstoneRepository;
import com.vaultsync.util.HashUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The whole server over HTTP: how the key comes and goes, what agents can do, and what is left behind. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ExtendWith(OutputCaptureExtension.class)
class AgentAccessTest {

    private static final String SYNC_TOKEN = "sync-token-".repeat(6);
    private static final String MCP_TOKEN = "mcp-token-".repeat(6);
    private static final byte[] KEY = HexFormat.of().parseHex("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f");

    @TempDir
    static Path root;

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry settings) {
        settings.add("server.ssl.enabled", () -> false);
        settings.add("vault-sync.storage-path", () -> root.resolve("vault").toString());
        settings.add("vault-sync.token", () -> SYNC_TOKEN);
        settings.add("vault-sync.mcp-token", () -> MCP_TOKEN);
        settings.add("spring.datasource.url", () -> "jdbc:h2:file:" + root.resolve("data/metadata"));
    }

    @Value("${local.server.port}")
    int port;
    @Autowired
    AgentAccess access;
    @Autowired
    FileRepository files;
    @Autowired
    TombstoneRepository tombstones;
    @Autowired
    com.vaultsync.service.SyncService sync;

    private final HttpClient http = HttpClient.newHttpClient();
    private final ObjectMapper json = new ObjectMapper();

    @AfterEach
    void empty() throws Exception {
        if (access.state() != AgentAccess.State.OPEN) open(KEY, true);
        for (String path : call("vault_list", Map.of()).split("\n")) if (!path.equals("(empty)")) call("vault_delete", Map.of("path", path));
        access.close();
    }

    @Test
    void isOffUntilTheUserTurnsItOn() throws Exception {
        assertThat(access.state()).isEqualTo(AgentAccess.State.OFF);
        assertThat(call("vault_list", Map.of())).contains("AI access to this vault is off");
        assertThat(open(KEY, false).statusCode()).isEqualTo(409);
        assertThat(access.state()).isEqualTo(AgentAccess.State.OFF);
    }

    @Test
    void waitsForADeviceAfterARestartAndOpensAgainWithoutTheUser() throws Exception {
        open(KEY, true);
        access.forget();

        assertThat(access.state()).isEqualTo(AgentAccess.State.LOCKED);
        assertThat(call("vault_list", Map.of())).contains("The vault is locked");
        assertThat(open(KEY, false).statusCode()).isEqualTo(200);
        assertThat(access.state()).isEqualTo(AgentAccess.State.OPEN);
    }

    @Test
    void turningItOffForgetsTheKeyAndHoldsAgainstOtherDevices() throws Exception {
        open(KEY, true);
        call("vault_write", Map.of("path", "a.md", "content", "text"));

        assertThat(send("DELETE", "/api/agent-access", null, SYNC_TOKEN).statusCode()).isEqualTo(204);

        assertThat(call("vault_read", Map.of("path", "a.md"))).contains("is off");
        assertThat(open(KEY, false).statusCode()).isEqualTo(409);
    }

    @Test
    void tellsTheAgentTokenOnlyToTheKeyOfTheVault() throws Exception {
        assertThat(json.readTree(open(KEY, true).body()).get("token").asText()).isEqualTo(MCP_TOKEN);
        call("vault_write", Map.of("path", "a.md", "content", "text"));
        byte[] other = KEY.clone();
        other[0] ^= 1;

        for (byte[] wrong : List.of(other, new byte[0], Arrays.copyOf(KEY, 16), new byte[1000])) {
            HttpResponse<String> refused = open(wrong, true);
            assertThat(refused.statusCode()).isIn(400, 403);
            assertThat(refused.body()).doesNotContain(MCP_TOKEN);
        }
        assertThat(call("vault_read", Map.of("path", "a.md"))).as("the right key is still in place").isEqualTo("text");
        assertThat(send("GET", "/api/agent-token", null, SYNC_TOKEN).body()).doesNotContain(MCP_TOKEN);
        assertThat(send("GET", "/api/agent-access", null, SYNC_TOKEN).body()).doesNotContain(MCP_TOKEN);
    }

    @Test
    void answersNobodyWithoutTheRightToken() throws Exception {
        open(KEY, true);
        for (String token : new String[]{null, "", SYNC_TOKEN, MCP_TOKEN + "x"}) {
            HttpResponse<String> refused = rpc("tools/list", Map.of(), token);
            assertThat(refused.statusCode()).as("mcp with " + token).isEqualTo(401);
            assertThat(refused.headers().firstValue("WWW-Authenticate")).hasValue("Bearer");
        }
        for (String token : new String[]{null, "", MCP_TOKEN}) {
            assertThat(send("PUT", "/api/agent-access?enable=true", KEY, token).statusCode()).isEqualTo(401);
            assertThat(send("DELETE", "/api/agent-access", null, token).statusCode()).isEqualTo(401);
        }
        assertThat(access.state()).isEqualTo(AgentAccess.State.OPEN);
    }

    @Test
    void worksWithNotes() throws Exception {
        open(KEY, true);
        assertThat(call("vault_write", Map.of("path", "Проекты/План.md", "content", "one\ntwo\nthree"))).isEqualTo("ok: Проекты/План.md (13 bytes)");
        assertThat(call("vault_append", Map.of("path", "Проекты/План.md", "content", "\nfour $1"))).contains("now 21 bytes");
        assertThat(call("vault_edit", Map.of("path", "Проекты/План.md", "old_string", "two", "new_string", "$& \\1"))).contains("1 replacement");
        assertThat(call("vault_read", Map.of("path", "Проекты/План.md"))).isEqualTo("one\n$& \\1\nthree\nfour $1");
        assertThat(call("vault_read", Map.of("path", "Проекты/План.md", "from_line", 2, "lines", 2))).isEqualTo("[lines 2-3 of 4]\n$& \\1\nthree");
        assertThat(call("vault_read", Map.of("path", "Проекты/План.md", "from_line", 9))).contains("there is no line 9");
        assertThat(call("vault_edit", Map.of("path", "Проекты/План.md", "old_string", "o", "new_string", "0"))).contains("not unique");
        assertThat(call("vault_search", Map.of("query", "планы three"))).isEqualTo("Проекты/План.md:3: three");
        byte[] picture = {0, 1, (byte) 0xff, 13, 10};
        call("vault_write_file", Map.of("path", "Проекты/p.png", "content_base64", Base64.getEncoder().encodeToString(picture)));
        assertThat(Base64.getDecoder().decode(call("vault_read_file", Map.of("path", "Проекты/p.png")))).isEqualTo(picture);
        assertThat(call("vault_list", Map.of("folders", true))).isEqualTo("/ 1 notes, 1 other files\nПроекты/ 1 notes, 1 other files");

        assertThat(call("vault_move", Map.of("from", "Проекты/План.md", "to", "Архив/План.md"))).isEqualTo("ok: Проекты/План.md is now Архив/План.md");
        assertThat(call("vault_read", Map.of("path", "Проекты/План.md"))).contains("not found");
        assertThat(call("vault_move", Map.of("from", "Архив/План.md", "to", "Проекты/p.png"))).contains("already is a file");
        assertThat(call("vault_move", Map.of("from", "Архив/План.md", "to", "архив/план.md"))).contains("upper and lower case");
        assertThat(call("vault_list", Map.of("prefix", "Архив/"))).isEqualTo("Архив/План.md");
    }

    /** The index is kept between searches: whoever changes a note, the next search has to know. */
    @Test
    void findsWhatWasChangedAMomentAgoByAnAgentADeviceOrTheDisk() throws Exception {
        open(KEY, true);
        assertThat(call("vault_search", Map.of("query", "маяк"))).contains("no note holds");
        call("vault_write", Map.of("path", "a.md", "content", "маяк один"));
        assertThat(call("vault_search", Map.of("query", "маяк"))).isEqualTo("a.md:1: маяк один");
        call("vault_edit", Map.of("path", "a.md", "old_string", "маяк", "new_string", "порт"));
        assertThat(call("vault_search", Map.of("query", "маяк"))).contains("no note holds");
        call("vault_move", Map.of("from", "a.md", "to", "b.md"));
        assertThat(call("vault_search", Map.of("query", "порт"))).isEqualTo("b.md:1: порт один");

        String path = VaultCrypto.encryptPath(KEY, "b.md");
        byte[] blob = VaultCrypto.encryptBlob(KEY, "b.md", utf8("с телефона"));
        assertThat(upload(path, blob).statusCode()).isEqualTo(200);
        assertThat(call("vault_search", Map.of("query", "телефон"))).isEqualTo("b.md:1: с телефона");
        assertThat(call("vault_search", Map.of("query", "порт"))).contains("no note holds");

        Path onDisk = root.resolve("vault").resolve(path);
        Files.write(onDisk, VaultCrypto.encryptBlob(KEY, "b.md", utf8("прямо на диске сервера")));
        sync.indexPath(path);
        assertThat(call("vault_search", Map.of("query", "диск"))).isEqualTo("b.md:1: прямо на диске сервера");
        Files.delete(onDisk);
        sync.indexDeletion(path);
        assertThat(call("vault_search", Map.of("query", "диск"))).contains("no note holds");
    }

    @Test
    void findsTheNotesThatWereThereBeforeTheKeyCame() throws Exception {
        open(KEY, true);
        call("vault_write", Map.of("path", "a.md", "content", "маяк"));
        access.close();
        assertThat(call("vault_search", Map.of("query", "маяк"))).contains("is off");
        open(KEY, true);
        assertThat(call("vault_search", Map.of("query", "маяк"))).isEqualTo("a.md:1: маяк");
        access.forget();
        assertThat(call("vault_search", Map.of("query", "маяк"))).contains("is locked");
        open(KEY, false);
        assertThat(call("vault_search", Map.of("query", "маяк"))).isEqualTo("a.md:1: маяк");
    }

    /** Searches, writes and the switch at once: no deadlock, no lost change. */
    @Test
    void keepsUpWhenEverythingHappensAtOnce() throws Exception {
        open(KEY, true);
        try (var threads = java.util.concurrent.Executors.newFixedThreadPool(6)) {
            var work = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int t = 0; t < 3; t++) {
                int writer = t;
                work.add(threads.submit(() -> {
                    for (int i = 0; i < 30; i++) {
                        while (!call("vault_write", Map.of("path", writer + ".md", "content", "маяк" + i)).startsWith("ok")) Thread.onSpinWait();
                    }
                    return null;
                }));
                work.add(threads.submit(() -> {
                    for (int i = 0; i < 60; i++) assertThat(call("vault_search", Map.of("query", "маяк" + i % 30))).doesNotContain("could not do this");
                    return null;
                }));
            }
            for (int i = 0; i < 20; i++) {
                access.close();
                open(KEY, true);
            }
            for (var each : work) each.get(60, java.util.concurrent.TimeUnit.SECONDS);
        }
        assertThat(call("vault_search", Map.of("query", "маяк29")).split("\n")).containsExactlyInAnyOrder("0.md:1: маяк29", "1.md:1: маяк29", "2.md:1: маяк29");
        assertThat(call("vault_search", Map.of("query", "маяк28"))).contains("no note holds");
    }

    @Test
    void refusesPathsOutsideTheVaultAndObsidiansFolder() throws Exception {
        open(KEY, true);
        for (String path : List.of("", "/etc/passwd", "../x.md", "a/../../x.md", "a//b.md", "a/",
                ".obsidian/plugins/x/main.js", "./.obsidian/app.json", ".Obsidian/app.json", "\\.obsidian\\app.json", ".obsidian\\app.json")) {
            assertThat(call("vault_write", Map.of("path", path, "content", "x"))).as(path).containsAnyOf("invalid vault path", "read-only");
        }
        assertThat(files.count()).isZero();
    }

    @Test
    void writesWhatADeviceAccepts() throws Exception {
        open(KEY, true);
        call("vault_write", Map.of("path", "a.md", "content", "one"));
        String path = VaultCrypto.encryptPath(KEY, "a.md");
        var first = files.findById(path).orElseThrow();
        call("vault_write", Map.of("path", "a.md", "content", "two"));
        var second = files.findById(path).orElseThrow();

        assertThat(second.getStampVersion()).isGreaterThan(first.getStampVersion());
        assertThat(second.getHash()).isEqualTo(HashUtil.sha256(VaultCrypto.encryptBlob(KEY, "a.md", utf8("two"))));
        assertThat(second.getStampMac()).isEqualTo(VaultCrypto.versionMac(KEY, path, second.getHash(), second.getStampVersion()));

        call("vault_delete", Map.of("path", "a.md"));
        var tombstone = tombstones.findById(path).orElseThrow();
        assertThat(tombstone.getProof()).isEqualTo(VaultCrypto.deletionProof(KEY, path, second.getHash()));
    }

    /** What AI access must not change: a stolen disk, backup or log holds ciphertext only. */
    @Test
    void leavesNoKeyTextOrNameBehind(CapturedOutput log) throws Exception {
        open(KEY, true);
        call("vault_write", Map.of("path", "Secretfolder/Secretname.md", "content", "Secrettext one"));
        call("vault_edit", Map.of("path", "Secretfolder/Secretname.md", "old_string", "one", "new_string", "two"));
        call("vault_search", Map.of("query", "Secrettext"));
        call("vault_read", Map.of("path", "Secretfolder/Missingsecret.md"));
        call("vault_move", Map.of("from", "Secretfolder/Secretname.md", "to", "Secretfolder/Secretother.md"));

        List<byte[]> secrets = List.of(KEY, utf8(HexFormat.of().formatHex(KEY)), utf8(Base64.getEncoder().encodeToString(KEY)),
                utf8("Secret"), utf8("secret"), "Secret".getBytes(StandardCharsets.UTF_16LE), "Secret".getBytes(StandardCharsets.UTF_16BE));
        int seen = 0;
        try (var walk = Files.walk(root)) {
            for (Path file : walk.toList()) {
                assertThat(file.toString().toLowerCase()).doesNotContain("secret");
                if (!Files.isRegularFile(file)) continue;
                seen++;
                String bytes = new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1);
                for (byte[] secret : secrets) assertThat(bytes.contains(new String(secret, StandardCharsets.ISO_8859_1))).as(file.toString()).isFalse();
            }
        }
        assertThat(seen).isGreaterThan(2);
        assertThat(log.getAll()).contains("AI access: open").doesNotContain("Secret", "secret", MCP_TOKEN, SYNC_TOKEN,
                HexFormat.of().formatHex(KEY), Base64.getEncoder().encodeToString(KEY));
    }

    @Test
    void describesEveryToolAndArgument() throws Exception {
        JsonNode tools = result(rpc("tools/list", Map.of(), MCP_TOKEN)).get("tools");
        assertThat(tools).extracting(tool -> tool.get("name").asText()).containsExactlyInAnyOrder("vault_read", "vault_write",
                "vault_read_file", "vault_write_file", "vault_append", "vault_edit", "vault_move", "vault_delete", "vault_list", "vault_search");
        for (JsonNode tool : tools) {
            assertThat(tool.get("description").asText()).isNotBlank();
            assertThat(tool.get("annotations").has("readOnlyHint")).isTrue();
            tool.get("inputSchema").get("properties").forEach(p -> assertThat(p.get("description").asText()).as(tool.toString()).isNotBlank());
        }
        JsonNode hello = result(rpc("initialize", Map.of("protocolVersion", "2025-06-18", "capabilities", Map.of(),
                "clientInfo", Map.of("name", "test", "version", "1")), MCP_TOKEN));
        assertThat(hello.get("instructions").asText()).contains("Projects/Roadmap.md");
        assertThat(hello.get("serverInfo").get("name").asText()).isEqualTo("Cipher Sync");
        assertThat(hello.get("serverInfo").get("version").asText()).matches("\\d+\\.\\d+\\.\\d+");
    }

    private HttpResponse<String> open(byte[] key, boolean enable) throws Exception {
        return send("PUT", "/api/agent-access" + (enable ? "?enable=true" : ""), key, SYNC_TOKEN);
    }

    private HttpResponse<String> send(String method, String path, byte[] body, String token) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).header("Content-Type", "application/octet-stream")
                .method(method, body == null ? BodyPublishers.noBody() : BodyPublishers.ofByteArray(body));
        if (token != null) request.header("X-Auth-Token", token);
        return http.send(request.build(), BodyHandlers.ofString());
    }

    /** What a device does: one chunk, then the end of the upload over the stored version. */
    private HttpResponse<String> upload(String path, byte[] blob) throws Exception {
        URI api = URI.create("http://localhost:" + port + "/api/");
        http.send(HttpRequest.newBuilder(api.resolve("upload-chunk")).header("X-Auth-Token", SYNC_TOKEN).header("X-Upload-Id", "u1")
                .header("X-Chunk-Index", "0").header("X-Chunk-Offset", "0").header("X-Device-Id", "phone").header("Content-Type", "application/octet-stream")
                .POST(BodyPublishers.ofByteArray(blob)).build(), BodyHandlers.ofString());
        return http.send(HttpRequest.newBuilder(api.resolve("upload-finalize")).header("X-Auth-Token", SYNC_TOKEN).header("X-Upload-Id", "u1")
                .header("X-Path", java.net.URLEncoder.encode(path, StandardCharsets.UTF_8)).header("X-Hash", HashUtil.sha256(blob))
                .header("X-Base-Hash", files.findById(path).orElseThrow().getHash()).header("X-Device-Id", "phone")
                .POST(BodyPublishers.noBody()).build(), BodyHandlers.ofString());
    }

    private HttpResponse<String> rpc(String method, Map<String, ?> params, String token) throws Exception {
        String body = json.writeValueAsString(Map.of("jsonrpc", "2.0", "id", 1, "method", method, "params", params));
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/mcp")).header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream").POST(BodyPublishers.ofString(body));
        if (token != null) request.header("Authorization", "Bearer " + token);
        return http.send(request.build(), BodyHandlers.ofString());
    }

    private JsonNode result(HttpResponse<String> response) throws Exception {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return json.readTree(response.body()).get("result");
    }

    private String call(String tool, Map<String, ?> arguments) throws Exception {
        JsonNode result = result(rpc("tools/call", Map.of("name", tool, "arguments", arguments), MCP_TOKEN));
        return result.get("content").get(0).get("text").asText();
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
