# Encryption design

Cipher Sync encrypts the vault on the device and inside the local MCP bridge (`cipher-sync-mcp`).
The server is zero-knowledge: it stores and relays ciphertext, and it never holds the vault key.

```mermaid
flowchart TB
    kdf["Passphrase + per-vault Salt<br/>(stored in OS Keychain / VAULT_CONNECTION)"] -->|"PBKDF2-HMAC-SHA256<br/>600,000 iterations"| key["256-bit Vault Key<br/>(devices &amp; cipher-sync-mcp only)"]

    key -->|"HMAC-SHA256(key, 0x01 || len || path || plain)[0..12]<br/>+ AES-256-GCM (AAD = path)"| blob["Content Blob<br/>'VSE' | 0x01 | nonce(12) | ciphertext + tag(16)"]
    key -->|"HMAC-SHA256(key, 0xfe || component)[0..12]<br/>+ AES-256-GCM (AAD = 'vault-path') -> base32"| name["Encrypted Path<br/>base32 components (chunked 8N-... past 200 chars)"]
    key -->|"HMAC-SHA256 domain-separated stamps"| macs["Anti-Rollback &amp; Deletion Proofs<br/>cipher-sync/version/v1 · cipher-sync/delete/v1"]

    blob & name & macs -->|"HTTPS / WSS"| srv[("Zero-Knowledge Server<br/>stores encrypted paths, SHA-256 hashes,<br/>sequence numbers &amp; signed tombstones")]
```

## Threat model

| Protected against | How |
|---|---|
| Someone reading the server's disk or its backups | Only ciphertext is stored: content, file names and folder names |
| Someone reading the traffic | Only ciphertext is sent, inside TLS when the server is behind a TLS proxy |
| A server that swaps one file's content for another's | The relative plaintext path is authenticated together with the content as GCM AAD |
| A server that rolls a file back to an older version | Every write carries a monotonically growing version number authenticated with `versionMac`; clients and the MCP bridge refuse older or unsigned versions |
| A server that invents deletions to empty the vault | Client and MCP deletions carry a `deletionProof` bound to the deleted blob's SHA-256 hash; unverified bulk deletions trip the mass-deletion safety valve, and a replaced server database carries a distinct identity |
| A wrong passphrase on one device | The sync stops instead of treating the vault as empty |

Not protected against: a compromised device or agent host (it holds the key), and a malicious server that withholds new updates altogether. The server also learns the shape of the vault: how many files there are, how large each one is, how the folder tree is nested, and when a file changes.

## Key

`key = PBKDF2-HMAC-SHA256(passphrase, salt, 600 000 iterations)`, 256 bits.

The passphrase and the per-vault salt are kept in Obsidian's OS-backed keychain (or in a `VAULT_CONNECTION` key next to the MCP bridge). Neither is sent to the server. PBKDF2 runs in native WebCrypto off the UI thread. Argon2id was considered and rejected: the available synchronous JavaScript implementations freeze the Obsidian interface for seconds, worst on mobile. PBKDF2 is not memory-hard, so use a long passphrase.

## Content

Each file becomes one self-describing blob:

```
"VSE" (3 bytes) | version (1 byte, 0x01) | nonce (12 bytes) | AES-256-GCM ciphertext + 16-byte tag
```

- The relative path is bound as associated data (AAD), so a blob does not decrypt at another path.
- The nonce is derived deterministically, with explicit little-endian path length to prevent boundary collisions:
  `nonce = HMAC-SHA256(key, version (1B) | pathByteLength (4B LE) | path | plaintext)[0..12]`.

This makes the encryption *convergent*: the same content at the same path always gives the same blob. The sync protocol depends on it: the server compares SHA-256 hashes of blobs to detect unchanged files and to resolve conflicts without reading plaintext. A `(key, nonce)` pair repeats only for the identical `(key, path, plaintext)` tuple, which is safe for AES-GCM.

## Names

Every path component is encrypted on its own with AES-256-GCM (AAD `"vault-path"`) and a domain-separated deterministic nonce `HMAC-SHA256(key, 0xfe | component)[0..12]`, then encoded in lowercase base32 (`a-z`, `2-7`). To stay below the 255-byte filesystem filename limit, any encrypted component exceeding 200 characters is split into 180-character segments prefixed with `8<N>-<chunk0>` (since `8` and `-` never appear in lowercase base32) and rejoined transparently on decrypt.

## Signed versions and deletions

- **Version stamp (`versionMac`)**: `HMAC-SHA256(key, "cipher-sync/version/v1\0" | encPath | "\0" | blobHashHex | "\0" | version)`. Every writer increments the per-path version and signs it; devices and `cipher-sync-mcp` track the highest version seen per path and reject older or unsigned blobs.
- **Deletion proof (`deletionProof`)**: `HMAC-SHA256(key, "cipher-sync/delete/v1\0" | encPath | "\0" | blobHashHex)`. Bound to both the encrypted path and the deleted blob's hash so an old tombstone cannot be replayed against new content at the same path.

## What the server does

It stores blobs under encrypted paths, hashes them, orders changes with a sequence number, and relays version stamps and deletion records. It never decrypts. Searching and reading notes happen on a device or inside [`local-mcp/`](../local-mcp), where the key lives.

## Changing the key

A new passphrase or salt changes every path and every blob. To the server that looks like the whole vault being deleted and replaced. Change the key only with the server stopped: re-encrypt the stored vault, clear the server's metadata, start it, then enter the new passphrase and salt on every device.

## Implementation

- Plugin: [`src/crypto/`](../src/crypto), built on WebCrypto and the audited [noble](https://paulmillr.com/noble/) libraries.
- The MCP bridge and server-side tools: [`local-mcp/vault-crypto.mjs`](../local-mcp/vault-crypto.mjs), verified against the shared known-answer vectors in [`test/vectors/crypto-v1.json`](../test/vectors/crypto-v1.json).
