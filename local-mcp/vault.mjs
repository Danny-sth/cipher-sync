// The vault as an agent sees it: real paths and plaintext on this side, encrypted paths and
// blobs on the server's side. `call(name, args)` reaches the server's blob tools (get_blob,
// put_blob, list_blobs, delete_blob); `versions` remembers the highest version of each path
// this bridge has seen, which is what lets it refuse a rollback.
import { createHash } from 'node:crypto';
import { encryptBlob, decryptBlob, encryptPath, decryptPath, deletionProof, versionMac } from './vault-crypto.mjs';

const sha256 = (bytes) => createHash('sha256').update(bytes).digest('hex');

function checkPath(p) {
  p = (p || '').replace(/\\/g, '/');
  if (!p || p.startsWith('/') || p.split('/').includes('..')) throw new Error('invalid vault path: ' + p);
  return p;
}

/** A path a tool may write to or delete. Obsidian's configuration folder is off limits: plugin
 *  code and settings there are run and trusted by the app, and this bridge is driven by an AI. */
function checkWritablePath(p) {
  const real = checkPath(p);
  if (real === '.obsidian' || real.startsWith('.obsidian/')) throw new Error('the configuration folder is read-only through this bridge: ' + real);
  return real;
}

// Search goes by words, not by an exact substring: the question is a phrase ("where does the
// author live") and the note says it differently ("now lives in São Paulo").
const CYR = { а: 'a', б: 'b', в: 'v', г: 'g', д: 'd', е: 'e', ж: 'zh', з: 'z', и: 'i', й: 'i',
  к: 'k', л: 'l', м: 'm', н: 'n', о: 'o', п: 'p', р: 'r', с: 's', т: 't', у: 'u', ф: 'f', х: 'h',
  ц: 'c', ч: 'ch', ш: 'sh', щ: 'sch', ъ: '', ы: 'y', ь: '', э: 'e', ю: 'yu', я: 'ya' };

// One spelling for comparison: no case, no diacritics (ё → е, ó → o), and Cyrillic written
// in Latin letters, so a query in either script finds a note in the other.
const fold = (s) => s.normalize('NFD').replace(/[̀-ͯ]/g, '').toLowerCase()
  .replace(/[а-я]/g, (ch) => (ch in CYR ? CYR[ch] : ch));
// Numbers joined by points are one word, such as a version or a date. Words of one or two letters
// are mostly prepositions and count only in a query of nothing else.
const wordsOf = (s) => {
  const words = fold(s).match(/\p{N}+(?:\.\p{N}+)+|[\p{L}\p{N}]+/gu) ?? [];
  const long = words.filter((w) => w.length > 2);
  return long.length ? long : words;
};

function matchLines(plain, words) {
  const scored = [];
  for (const line of plain.split('\n')) {
    const folded = fold(line);
    const hits = words.filter((w) => folded.includes(w)).length;
    if (hits) scored.push({ hits, line: line.trim() });
  }
  scored.sort((a, b) => b.hits - a.hits);
  return scored;
}

/** Raised when the server hands out content this bridge must not trust. */
export class RefusedVersion extends Error {}

/**
 * @param {{ key: Buffer, call: (name: string, args: object) => Promise<any>,
 *           versions: { get(encPath: string): { version: number, hash: string } | undefined,
 *                       set(encPath: string, seen: { version: number, hash: string }): void } }} deps
 */
export function createVault({ key, call, versions }) {
  /**
   * The same rule a device applies: content is taken only with a stamp made with the vault key,
   * and never one older than what was seen. A server (or whoever took it over) can therefore
   * neither forge a note nor quietly bring back an old version of it.
   */
  function accept(real, encPath, blob, version, mac) {
    const hash = sha256(blob);
    const seen = versions.get(encPath);
    if (!version || !mac) {
      if (!seen) return; // written before versions were stamped
      throw new RefusedVersion(`${real}: the server returned content without a version stamp, though version ${seen.version} was seen before. Either the server is older than 3.6.0 (update it) or it is not to be trusted.`);
    }
    if (mac !== versionMac(key, encPath, hash, version)) {
      throw new RefusedVersion(`${real}: the version stamp was not made with the vault key`);
    }
    if (seen && (version < seen.version || (version === seen.version && hash !== seen.hash))) {
      throw new RefusedVersion(`${real}: the server returned version ${version}, older than version ${seen.version} seen before (a rollback)`);
    }
    if (!seen || version > seen.version) versions.set(encPath, { version, hash });
  }

  /** The current content of a path, checked and decrypted; null where the path does not exist. */
  async function open(real) {
    const encPath = encryptPath(key, real);
    const r = await call('get_blob', { path: encPath });
    if (!r.success) return null;
    const blob = Buffer.from(r.blobBase64, 'base64');
    accept(real, encPath, blob, r.version, r.versionMac);
    return { encPath, blob, plain: decryptBlob(key, real, blob) };
  }

  /**
   * Stores content with a version stamp. The server answers "stale version N" when the path is
   * already at N or higher (another writer got there first): the stamp is then made above N.
   */
  async function store(real, plain) {
    const encPath = encryptPath(key, real);
    const blob = encryptBlob(key, real, plain);
    const hash = sha256(blob);
    let version = Math.max(Date.now(), (versions.get(encPath)?.version ?? 0) + 1);
    for (let attempt = 0; attempt < 3; attempt++) {
      const r = await call('put_blob', { path: encPath, blobBase64: blob.toString('base64'), version, versionMac: versionMac(key, encPath, hash, version) });
      if (r.success) {
        versions.set(encPath, { version, hash });
        return;
      }
      const stale = /^stale version (\d+)$/.exec(r.error || '');
      if (!stale) throw new Error('write failed: ' + (r.error || 'unknown'));
      version = Number(stale[1]) + 1;
    }
    throw new Error('write failed: the version kept moving');
  }

  /** Deletes what `open` returned. The deletion is signed with the vault key, so devices apply it as the
   *  user's own act (an unsigned mass deletion is held back by the plugin as a possible server fault). */
  async function erase({ encPath, blob }) {
    const hash = sha256(blob);
    const r = await call('delete_blob', { path: encPath, proof: deletionProof(key, encPath, hash), hash });
    if (!r.success) throw new Error('delete failed: ' + (r.error || 'unknown'));
  }

  async function listPaths(prefix, sinceMs) {
    const r = await call('list_blobs', {});
    const out = [];
    for (const b of r.blobs || []) {
      if (sinceMs && !(b.mtime > sinceMs)) continue;
      let real; try { real = decryptPath(key, b.path); } catch { continue; }
      if (prefix && !real.startsWith(prefix)) continue;
      out.push({ path: real, mtime: b.mtime });
    }
    // With `since` the newest come first, since freshness is the point of the query. Without it: alphabetical.
    out.sort(sinceMs ? (a, b) => b.mtime - a.mtime : (a, b) => a.path.localeCompare(b.path));
    return out.map((o) => o.path);
  }

  return {
    /** @returns {Promise<Buffer>} */
    async read(path) {
      const real = checkPath(path);
      const cur = await open(real);
      if (!cur) throw new Error('not found: ' + real);
      return cur.plain;
    },

    async write(path, bytes) {
      const real = checkWritablePath(path);
      await store(real, bytes);
      return real;
    },

    /** @returns {Promise<{ path: string, size: number }>} */
    async append(path, bytes) {
      const real = checkWritablePath(path);
      const cur = await open(real);
      const full = cur ? Buffer.concat([cur.plain, bytes]) : bytes;
      await store(real, full);
      return { path: real, size: full.length };
    },

    /** Replaces an exact fragment and leaves the rest of the note as it is. */
    async edit(path, oldString, newString, replaceAll = false) {
      const real = checkWritablePath(path);
      if (!oldString) throw new Error('old_string required');
      if (oldString === newString) throw new Error('old_string and new_string are identical: nothing to change');
      const cur = await open(real);
      if (!cur) throw new Error('not found: ' + real);
      const content = cur.plain.toString('utf8');
      const count = content.split(oldString).length - 1;
      if (count === 0) throw new Error(`old_string not found in ${real}: ${oldString.slice(0, 60)}…`);
      if (count > 1 && !replaceAll) throw new Error(`old_string is not unique (${count} matches): extend the fragment or pass replace_all=true`);
      // Replace through a function: JS reads a string new_string as a pattern ($`, $', $&, $1),
      // and a `$`` in an edit once inserted the whole text before the match and doubled a note.
      const updated = replaceAll ? content.split(oldString).join(newString) : content.replace(oldString, () => newString);
      const bytes = Buffer.from(updated, 'utf8');
      await store(real, bytes);
      return { path: real, replaced: replaceAll ? count : 1, size: bytes.length };
    },

    async remove(path) {
      const real = checkWritablePath(path);
      const cur = await open(real);
      if (!cur) throw new Error('delete failed: not found: ' + real);
      await erase(cur);
      return real;
    },

    /**
     * Gives a file another path. The new path is written before the old one is deleted, so a move
     * that breaks off leaves both and never neither.
     */
    async move(from, to) {
      const source = checkWritablePath(from);
      const target = checkWritablePath(to);
      if (target.endsWith('/')) throw new Error('`to` is the whole new path, with the name of the file: ' + target);
      if (source === target) throw new Error('`from` and `to` are the same path: ' + source);
      // On macOS and Windows both names are one file, and deleting the old one would delete the note.
      if (source.normalize('NFC').toLowerCase() === target.normalize('NFC').toLowerCase()) {
        throw new Error('the paths differ only in upper and lower case, which some devices take for one file: rename it to another name first');
      }
      const cur = await open(source);
      if (!cur) throw new Error('not found: ' + source);
      if (await open(target)) throw new Error('there already is a file at ' + target + ': nothing was moved');
      await store(target, cur.plain);
      const now = await open(source);
      if (!now?.blob.equals(cur.blob)) {
        throw new Error(`${source} was changed or deleted by another device during the move. It was left as it is, and ${target} holds the text from before that change`);
      }
      try {
        await erase(now);
      } catch (e) {
        throw new Error(`${target} was written, but ${source} is still there: ${e.message}`);
      }
      return { from: source, to: target };
    },

    list(prefix = '', sinceMs) {
      return listPaths(prefix, sinceMs);
    },

    /** Every folder with the number of files in it, those of its subfolders included; "/" is the whole vault. */
    async folders(prefix = '') {
      const counts = new Map();
      for (const path of await listPaths(prefix)) {
        const parents = path.split('/').slice(0, -1);
        for (const folder of ['/', ...parents.map((_, i) => parents.slice(0, i + 1).join('/') + '/')]) {
          const count = counts.get(folder) ?? { notes: 0, other: 0 };
          count[path.endsWith('.md') ? 'notes' : 'other']++;
          counts.set(folder, count);
        }
      }
      return [...counts].map(([folder, count]) => ({ folder, ...count })).sort((a, b) => a.folder.localeCompare(b.folder));
    },

    /** Up to 40 lines of "path: matching line", best notes first. */
    async search(query, prefix = '') {
      const words = wordsOf(query);
      if (!words.length) throw new Error('the query holds no word to look for');
      const paths = (await listPaths(prefix)).filter((p) => p.endsWith('.md'));
      // The question is a phrase and the note uses its own words, so requiring every word would
      // miss it. Words are weighted instead: a rare query word says more about a note than one
      // found almost everywhere. Matches are collected first and ranked afterwards.
      const found = [];
      const refused = [];
      const seen = new Map(words.map((w) => [w, 0]));
      for (const real of paths) {
        const hit = new Set(words.filter((w) => fold(real).includes(w)));
        const times = new Map([...hit].map((w) => [w, 2]));
        let lines = [];
        if (hit.size !== words.length) {
          let plain;
          try {
            const cur = await open(real);
            if (!cur) continue;
            plain = cur.plain.toString('utf8');
          } catch (e) {
            if (e instanceof RefusedVersion) refused.push(real);
            continue;
          }
          const folded = fold(plain);
          for (const w of words) {
            const count = folded.split(w).length - 1;
            if (count) { hit.add(w); times.set(w, count); }
          }
          if (!hit.size) continue;
          lines = matchLines(plain, words).slice(0, 3).map(({ line }) => `${real}: ${line.slice(0, 200)}`);
        }
        if (!lines.length) lines = [`${real} (path match)`];
        for (const w of hit) seen.set(w, seen.get(w) + 1);
        found.push({ words: hit, times, lines });
      }
      // A word weighs more the fewer notes contain it, and a note ranks higher the more often
      // the word occurs in it.
      const weight = (w) => 1 / Math.log(1 + (seen.get(w) || 1));
      for (const f of found) {
        f.score = [...f.words].reduce((sum, w) => sum + weight(w) * (1 + Math.log(f.times.get(w) || 1)), 0);
      }
      found.sort((a, b) => b.score - a.score);
      const hits = found.flatMap((f) => f.lines).slice(0, 40);
      if (refused.length) hits.push(`(${refused.length} note(s) left out: the server returned a version this bridge refuses, e.g. ${refused[0]})`);
      return hits;
    },

    /** How many of the server's paths this key opens: the check that the key is the vault's. */
    async probe() {
      const r = await call('list_blobs', {});
      const blobs = r.blobs || [];
      let opened = 0;
      for (const b of blobs) {
        try { decryptPath(key, b.path); opened++; } catch { /* another key's path */ }
      }
      return { total: blobs.length, opened };
    },
  };
}
