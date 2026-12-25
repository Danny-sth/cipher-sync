package com.vaultsync.controller;

import com.vaultsync.mcp.AgentAccess;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Arrays;
import java.util.Map;

/**
 * Where a device turns AI access on and off. The token of the MCP endpoint opens the notes in
 * plain text while access is on, so it is told only in answer to the right vault key: the sync
 * token alone, which every other {@code /api} call takes, must not lead to readable notes.
 */
@RestController
@RequestMapping("/api/agent-access")
public class AgentAccessController {

    private final AgentAccess access;
    private final String mcpToken;

    public AgentAccessController(AgentAccess access, @Value("${vault-sync.mcp-token}") String mcpToken) {
        this.access = access;
        this.mcpToken = mcpToken;
    }

    /** The body is the 32 bytes of the key: a JSON string would stay in memory with no way to wipe it. */
    @PutMapping(consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public ResponseEntity<Map<String, String>> open(@RequestBody byte[] key,
                                                    @RequestParam(defaultValue = "false") boolean enable) {
        try {
            access.open(key, enable);
            return answer(HttpStatus.OK, Map.of("token", mcpToken));
        } catch (AgentAccess.DisabledException e) {
            return answer(HttpStatus.CONFLICT, Map.of("error", "AI access is off"));
        } catch (AgentAccess.WrongKeyException e) {
            return answer(HttpStatus.FORBIDDEN, Map.of("error", "not the key of this vault"));
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    @DeleteMapping
    public ResponseEntity<Void> close() {
        access.close();
        return ResponseEntity.noContent().build();
    }

    private static ResponseEntity<Map<String, String>> answer(HttpStatus status, Map<String, String> body) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(body);
    }
}
