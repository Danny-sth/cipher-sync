package com.vaultsync.mcp;

import com.vaultsync.crypto.VaultCrypto;
import com.vaultsync.model.FileChanges;
import com.vaultsync.repository.FileRepository;
import com.vaultsync.service.FileStorageService;
import com.vaultsync.util.HashUtil;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.util.Iterator;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Keeps {@link NoteSearch} equal to the vault for as long as {@link AgentAccess} holds the key, so
 * that a search reads the few notes it shows and not the whole vault.
 *
 * <p>There is one way into the index: a path is put in {@link #changed}, and {@link #catchUp()}
 * takes over what the disk holds there now. When the key comes, every path is a changed one. That is
 * done in the background, and again before each search, which so never misses a change made before it.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class NoteIndex {

    /** A note may be written over again while it is being shown; a search does not chase it for ever. */
    private static final int ATTEMPTS = 3;

    private final AgentAccess access;
    private final FileRepository fileRepository;
    private final FileStorageService storage;

    /** Encrypted paths whose files are not yet, or no longer, as the index has them. */
    private final Set<String> changed = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean scheduled = new AtomicBoolean();
    private final ExecutorService background = Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().name("note-index").factory());

    /** Guards the two fields below. Never waited for by a thread that holds the key, which the holder may need. */
    private final ReentrantLock updating = new ReentrantLock();
    private volatile NoteSearch index;
    /** The number of the key the index was read with. */
    private long indexKey;

    private record Text(String hash, String text) {
    }

    @EventListener
    void on(FileChanges.Changed file) {
        if (index == null) return;
        changed.add(file.path());
        schedule();
    }

    /** Turned off, the words are let go of before the user is told that access is off. */
    @EventListener
    void on(AgentAccess.Changed event) {
        if (access.openKey() == 0) catchUp();
        else schedule();
    }

    NoteSearch.Result search(String query, String prefix) {
        for (int attempt = 1; ; attempt++) {
            NoteSearch current = catchUp();
            boolean last = attempt == ATTEMPTS;
            boolean[] stale = new boolean[1];
            NoteSearch.Result result = access.withKey(key -> {
                if (current == null) throw new VaultException("AI access was turned on again just now: repeat the search");
                return current.search(query, prefix, (path, hash) -> {
                    String encryptedPath = VaultCrypto.encryptPath(key, path);
                    Text now = read(key, path, encryptedPath);
                    if (now != null && now.hash().equals(hash)) return now.text();
                    changed.add(encryptedPath);
                    stale[0] = true;
                    return null;
                });
            });
            if (!stale[0] || last) return result;
        }
    }

    private void schedule() {
        if (!scheduled.compareAndSet(false, true)) return;
        background.execute(() -> {
            scheduled.set(false);
            try {
                catchUp();
            } catch (RuntimeException e) {
                log.error("The search index was not updated: {}", e.getClass().getName());
            }
        });
    }

    /** @return the index with every change so far in it, or null while there is no key */
    private NoteSearch catchUp() {
        updating.lock();
        try {
            long key = access.openKey();
            if (key != indexKey) {
                if (index != null) index.close();
                index = null;
                changed.clear();
                indexKey = key;
                if (key == 0) return null;
                index = new NoteSearch(); // from here on changes are taken down, so none falls between
                changed.addAll(fileRepository.findAllPaths());
            }
            if (index == null || changed.isEmpty()) return index;
            long start = System.nanoTime();
            int count = 0;
            for (Iterator<String> paths = changed.iterator(); paths.hasNext(); count++) {
                String path = paths.next();
                paths.remove(); // before it is read: a change made meanwhile puts it back
                if (access.openKey() != indexKey) return null; // turned off meanwhile
                // The key is taken for one note at a time, so that turning access off need not wait for them all.
                access.withKey(k -> {
                    update(k, path);
                    return null;
                });
            }
            index.refresh();
            log.debug("Search index: {} files in {} ms", count, (System.nanoTime() - start) / 1_000_000);
            return index;
        } finally {
            updating.unlock();
        }
    }

    private void update(byte[] key, String encryptedPath) {
        String path;
        try {
            path = VaultCrypto.decryptPath(key, encryptedPath);
        } catch (VaultCrypto.UndecryptableException e) {
            return; // a file that is not this vault's: a device passes it over too
        }
        if (!path.endsWith(".md")) return;
        Text note = read(key, path, encryptedPath);
        if (note == null) index.remove(path);
        else index.put(path, note.hash(), note.text());
    }

    /** The text of a note, or null where there is none that the key opens. */
    private Text read(byte[] key, String path, String encryptedPath) {
        try {
            byte[] blob = storage.loadBytes(encryptedPath);
            return new Text(HashUtil.sha256(blob), new String(VaultCrypto.decryptBlob(key, path, blob), StandardCharsets.UTF_8));
        } catch (NoSuchFileException | VaultCrypto.UndecryptableException e) {
            return null;
        } catch (IOException e) {
            log.warn("A note could not be read for the search: {}", e.getClass().getName());
            return null;
        }
    }

    @PreDestroy
    void stop() {
        background.shutdownNow();
    }
}
