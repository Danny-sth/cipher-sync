package com.vaultsync.controller;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * Tells a device the token of the MCP endpoint, so that the plugin can make the connection key of
 * an AI agent without asking for it. It gives a device nothing it could not do already: the sync
 * token that opens {@code /api} reads and writes the same encrypted files.
 */
@RestController
public class AgentTokenController {

    private final String mcpToken;

    public AgentTokenController(@Value("${vault-sync.mcp-token}") String mcpToken) {
        this.mcpToken = mcpToken;
    }

    @GetMapping("/api/agent-token")
    public ResponseEntity<Map<String, String>> agentToken() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("token", mcpToken));
    }
}
