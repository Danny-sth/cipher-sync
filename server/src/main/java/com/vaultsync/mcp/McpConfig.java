package com.vaultsync.mcp;

import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.PropertySource;

/**
 * The MCP endpoint. Its settings are part of the program and not of an installation, so they are
 * read from the jar whatever application.yml the server is started with.
 */
@Configuration
@PropertySource("classpath:mcp.properties")
public class McpConfig {
}
