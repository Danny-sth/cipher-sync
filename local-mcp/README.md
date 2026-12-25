# cipher-sync-mcp

An [MCP](https://modelcontextprotocol.io) server that gives AI agents the notes of an
[Obsidian](https://obsidian.md) vault synced with [Cipher Sync](https://github.com/Danny-sth/cipher-sync),
the self-hosted, end-to-end encrypted sync plugin.

The agent starts it as a stdio MCP server. It holds the vault key, shows the agent real paths
and plaintext, and talks to your sync server only in encrypted names and blobs. Obsidian does
not have to be running anywhere, and the server never sees a note.

## Before you begin

This package is one part of three. You also need:

1. your own Cipher Sync server: [run the server](https://github.com/Danny-sth/cipher-sync#1-run-the-server);
2. the Cipher Sync plugin in Obsidian, with encryption on: [install the plugin](https://github.com/Danny-sth/cipher-sync#2-install-the-plugin).

Then the plugin gives you one connection key: in its settings, under **AI agents**, press
**Connect**, then **Copy key**. It opens the whole vault, so keep it like a password.

## Install

```bash
npm install -g cipher-sync-mcp

VAULT_CONNECTION=cipher-sync-1... cipher-sync-mcp --check
```

Then give the agent the command `cipher-sync-mcp` with the same environment variable.

Tools: `vault_list`, `vault_search`, `vault_read`, `vault_write`, `vault_edit`, `vault_append`,
`vault_move`, `vault_delete`, `vault_read_file`, `vault_write_file`.

Setup, the list of settings and the security notes are in the
[Cipher Sync README](https://github.com/Danny-sth/cipher-sync#give-ai-agents-access-to-the-vault).
