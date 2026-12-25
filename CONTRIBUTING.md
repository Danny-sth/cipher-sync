# Contributing

Bug reports and pull requests are welcome.

## Layout

| Path | What it is |
|---|---|
| `src/` | The Obsidian plugin (TypeScript) |
| `test/` | Protocol test bench: the real sync classes against an in-memory server |
| `server/` | The sync server (Java 21, Spring Boot) |

## Plugin

```bash
npm install
npm run dev      # rebuild main.js on change
npm run lint
npm test
npm run build
```

To try a build, copy `main.js` and `manifest.json` into
`<vault>/.obsidian/plugins/cipher-sync/` and reload the plugin.

## Server

```bash
cd server
mvn verify
```

A local server for testing the plugin against:

```bash
cp .env.example .env    # fill in two tokens
docker compose up -d --build
```

## Rules of the road

- **A sync bug gets a scenario first.** Reproduce it in `test/protocol.test.ts` with two
  devices and the in-memory server, watch it fail, then fix it. The test bench is the
  specification of the protocol.
- **Never delete a file the server holds alive.** A file missing on one side is not a
  deletion. Only a deletion record is.
- **The server decrypts only for AI access.** Everything else that needs plaintext belongs on a
  device. The key and plaintext never go to the disk, the database or the log.
- **Changes to `src/crypto/` need a reason and a vector.** The format is versioned. A change
  that alters ciphertext must bump the blob version and add vectors, and
  `VaultCrypto.java` and `server/scripts/vault-crypto.mjs` must stay exact mirrors.
- The plugin follows the [Obsidian developer policies](https://docs.obsidian.md/Developer+policies):
  no telemetry, no self-update, network use disclosed in the README.

CI runs lint, tests and the build for the plugin, and `mvn verify` for the server.
