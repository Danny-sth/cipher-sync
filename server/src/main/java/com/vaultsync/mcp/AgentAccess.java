package com.vaultsync.mcp;

import com.vaultsync.crypto.VaultCrypto;
import com.vaultsync.model.SyncMeta;
import com.vaultsync.repository.FileRepository;
import com.vaultsync.repository.SyncMetaRepository;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

import java.security.MessageDigest;
import java.util.Arrays;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Function;

/**
 * Holds the vault key while AI agents have access to the notes.
 *
 * <p>A device of the user hands the key over; it stays in this object's memory and is never
 * written anywhere: not to the disk, the database or the log. A restart forgets it, and the
 * first device that connects brings it again. While access is off, or the key has not come yet,
 * the server is what it is without agents: a store of ciphertext it cannot read.
 *
 * <p>Whether access is on is the one thing kept in the database, so that turning it off on one
 * device holds against the others, which would otherwise bring the key back on their next connect.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AgentAccess {

    private static final String META_ENABLED = "agentAccess";

    private final SyncMetaRepository syncMetaRepository;
    private final FileRepository fileRepository;
    private final ApplicationEventPublisher events;

    /** Work with the key holds the read lock, so the key is never wiped under a write in progress. */
    private final ReadWriteLock lock = new ReentrantReadWriteLock();
    private byte[] key;
    /** Which key it is, counted from one: another key is another number. */
    private long keyNumber;

    /** Published after the key has come or gone; what that left is told by {@link #openKey()}. */
    record Changed() {
    }

    public enum State {
        /** The user has not turned access on, or has turned it off. */
        OFF,
        /** Access is on, and the server waits for a device to bring the key. */
        LOCKED,
        /** Agents can work with the notes. */
        OPEN
    }

    /** Raised when a device brings the key although access was turned off on another one. */
    public static class DisabledException extends RuntimeException {
    }

    /** Raised when the key does not open the file names of this vault. */
    public static class WrongKeyException extends RuntimeException {
    }

    public State state() {
        lock.readLock().lock();
        try {
            if (key != null) return State.OPEN;
            return enabled() ? State.LOCKED : State.OFF;
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Takes the vault key.
     *
     * @param enable true when the user turns access on, false when a device brings the key again
     */
    public void open(byte[] candidate, boolean enable) {
        lock.writeLock().lock();
        try {
            if (!enable && !enabled()) throw new DisabledException();
            if (candidate.length != VaultCrypto.KEY_LENGTH || !opensVault(candidate)) throw new WrongKeyException();
            if (key == null || !MessageDigest.isEqual(key, candidate)) keyNumber++;
            wipe();
            key = candidate.clone();
            if (enable) saveEnabled(true);
        } finally {
            lock.writeLock().unlock();
        }
        log.info("AI access: open");
        events.publishEvent(new Changed());
    }

    /** Turns access off for every device and forgets the key. */
    public void close() {
        lock.writeLock().lock();
        try {
            wipe();
            saveEnabled(false);
        } finally {
            lock.writeLock().unlock();
        }
        log.info("AI access: off");
        events.publishEvent(new Changed());
    }

    /** The number of the key that is held, or 0 while there is none. What was read with one key ends with it. */
    long openKey() {
        lock.readLock().lock();
        try {
            return key == null ? 0 : keyNumber;
        } finally {
            lock.readLock().unlock();
        }
    }

    /** Runs work that needs the key. The key must not be kept after it returns. */
    public <T> T withKey(Function<byte[], T> work) {
        lock.readLock().lock();
        try {
            if (key == null) {
                throw new VaultException(enabled()
                        ? "The vault is locked: the server was restarted and has not received the key yet. It opens by itself when one of the user's devices with AI access connects, so Obsidian has to be opened on one of them."
                        : "AI access to this vault is off. The user turns it on in Obsidian: settings of Cipher Sync, AI access.");
            }
            return work.apply(key);
        } finally {
            lock.readLock().unlock();
        }
    }

    @PreDestroy
    void forget() {
        lock.writeLock().lock();
        try {
            wipe();
        } finally {
            lock.writeLock().unlock();
        }
    }

    /** The rule a device follows too: a key that opens less than half of the names is another vault's. */
    private boolean opensVault(byte[] candidate) {
        var files = fileRepository.findAll();
        long opened = files.stream().filter(file -> {
            try {
                VaultCrypto.decryptPath(candidate, file.getPath());
                return true;
            } catch (VaultCrypto.UndecryptableException e) {
                return false;
            }
        }).count();
        return opened * 2 >= files.size();
    }

    private void wipe() {
        if (key != null) Arrays.fill(key, (byte) 0);
        key = null;
    }

    private boolean enabled() {
        return syncMetaRepository.findById(META_ENABLED).map(meta -> meta.getValue() == 1).orElse(false);
    }

    private void saveEnabled(boolean enabled) {
        syncMetaRepository.save(SyncMeta.builder().key(META_ENABLED).value(enabled ? 1 : 0).build());
    }
}
