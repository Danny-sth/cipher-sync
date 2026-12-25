package com.vaultsync.mcp;

import com.vaultsync.crypto.VaultCrypto;
import com.vaultsync.model.FileRecord;
import com.vaultsync.model.SyncMessage;
import com.vaultsync.repository.FileRepository;
import com.vaultsync.service.FileStorageService;
import com.vaultsync.service.SyncService;
import com.vaultsync.util.HashUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.text.Normalizer;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

/**
 * The vault by its real paths and text, for as long as {@link AgentAccess} holds the key. Text
 * lives in memory for the length of one call; what reaches the disk, the database and the devices
 * is what a device would have sent: a blob with a version stamp, or a signed deletion.
 */
@Service
@RequiredArgsConstructor
public class VaultNotes {

    /** The author of these changes in the sync protocol, where a device has its ID. */
    private static final String WRITER = "mcp";

    private final AgentAccess access;
    private final FileRepository fileRepository;
    private final FileStorageService storage;
    private final SyncService syncService;

    /** Changes made here go one at a time. */
    private final ReentrantLock writing = new ReentrantLock();
    /** One search at a time: each holds the words of the whole vault in memory. */
    private final ReentrantLock searching = new ReentrantLock();

    public record Note(String path, long mtime) {
    }

    public record Folder(String path, int notes, int other) {
    }

    /** @param sinceMs only what changed after this moment, newest first; null for everything, by name */
    public List<Note> list(String prefix, Long sinceMs) {
        return access.withKey(key -> listWith(key, prefix, sinceMs));
    }

    /** Every folder with the number of files in it, subfolders included; "/" is the whole vault. */
    public List<Folder> folders(String prefix) {
        Map<String, int[]> counts = new TreeMap<>();
        for (Note note : list(prefix, null)) {
            int kind = note.path().endsWith(".md") ? 0 : 1;
            counts.computeIfAbsent("/", folder -> new int[2])[kind]++;
            for (int slash = note.path().indexOf('/'); slash >= 0; slash = note.path().indexOf('/', slash + 1)) {
                counts.computeIfAbsent(note.path().substring(0, slash + 1), folder -> new int[2])[kind]++;
            }
        }
        return counts.entrySet().stream().map(e -> new Folder(e.getKey(), e.getValue()[0], e.getValue()[1])).toList();
    }

    public byte[] read(String path) {
        String real = checkPath(path);
        return access.withKey(key -> existing(key, real).plain());
    }

    public NoteSearch.Result search(String query, String prefix) {
        searching.lock();
        try {
            return access.withKey(key -> {
                List<String> paths = listWith(key, prefix, null).stream().map(Note::path).filter(p -> p.endsWith(".md")).toList();
                return NoteSearch.search(query, paths, path -> {
                    try {
                        Content content = open(key, path);
                        return content == null ? null : new String(content.plain(), StandardCharsets.UTF_8);
                    } catch (VaultCrypto.UndecryptableException e) {
                        return null; // a file that is not this vault's: a device passes it over too
                    }
                });
            });
        } finally {
            searching.unlock();
        }
    }

    public void write(String path, byte[] plain) {
        String real = checkWritablePath(path);
        change(key -> {
            store(key, real, plain);
            return null;
        });
    }

    /** @return the size of the note after it */
    public int append(String path, byte[] addition) {
        String real = checkWritablePath(path);
        return change(key -> {
            Content current = open(key, real);
            byte[] before = current == null ? new byte[0] : current.plain();
            byte[] full = Arrays.copyOf(before, before.length + addition.length);
            System.arraycopy(addition, 0, full, before.length, addition.length);
            storeOver(key, real, current, full);
            return full.length;
        });
    }

    /** Replaces the text of an existing note with what {@code edit} makes of it. */
    public int edit(String path, UnaryOperator<String> edit) {
        String real = checkWritablePath(path);
        return change(key -> {
            Content current = existing(key, real);
            byte[] updated = edit.apply(new String(current.plain(), StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8);
            storeOver(key, real, current, updated);
            return updated.length;
        });
    }

    public void delete(String path) {
        String real = checkWritablePath(path);
        change(key -> {
            erase(key, existing(key, real));
            return null;
        });
    }

    /** The new path is written before the old one is deleted: a move that breaks off leaves both, never neither. */
    public void move(String from, String to) {
        String source = checkWritablePath(from);
        String target = checkWritablePath(to);
        if (source.equals(target)) throw new VaultException("`from` and `to` are the same path: " + source);
        // On macOS and Windows both names are one file, and deleting the old one would delete the note.
        if (caseless(source).equals(caseless(target))) {
            throw new VaultException("the paths differ only in upper and lower case, which some devices take for one file: rename it to another name first");
        }
        change(key -> {
            Content current = existing(key, source);
            if (open(key, target) != null) throw new VaultException("there already is a file at " + target + ": nothing was moved");
            store(key, target, current.plain());
            if (!current.hash().equals(storedHash(current.encryptedPath()))) {
                throw new VaultException(source + " was changed or deleted by a device during the move. It was left as it is, and "
                        + target + " holds the text from before that change");
            }
            erase(key, current);
            return null;
        });
    }

    private record Content(String path, String encryptedPath, String hash, byte[] plain) {
    }

    private interface Work<T> {
        T with(byte[] key) throws IOException;
    }

    private <T> T change(Work<T> work) {
        writing.lock();
        try {
            return access.withKey(key -> {
                try {
                    return work.with(key);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } finally {
            writing.unlock();
        }
    }

    private List<Note> listWith(byte[] key, String prefix, Long sinceMs) {
        return fileRepository.findAll().stream()
                .filter(file -> sinceMs == null || file.getMtime() > sinceMs)
                .flatMap(file -> {
                    try {
                        return Stream.of(new Note(VaultCrypto.decryptPath(key, file.getPath()), file.getMtime()));
                    } catch (VaultCrypto.UndecryptableException e) {
                        return Stream.empty();
                    }
                })
                .filter(note -> prefix == null || note.path().startsWith(prefix))
                .sorted(sinceMs == null ? Comparator.comparing(Note::path) : Comparator.comparingLong(Note::mtime).reversed())
                .toList();
    }

    /** The current content of a path, or null where there is no file. */
    private Content open(byte[] key, String real) {
        String encryptedPath = VaultCrypto.encryptPath(key, real);
        try {
            byte[] blob = storage.loadBytes(encryptedPath);
            return new Content(real, encryptedPath, HashUtil.sha256(blob), VaultCrypto.decryptBlob(key, real, blob));
        } catch (NoSuchFileException e) {
            return null;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Content existing(byte[] key, String real) {
        Content content = open(key, real);
        if (content == null) throw new VaultException("not found: " + real);
        return content;
    }

    /** Stores text made from {@code current}, unless a device has changed the note since it was read. */
    private void storeOver(byte[] key, String real, Content current, byte[] plain) throws IOException {
        if (current != null && !current.hash().equals(storedHash(current.encryptedPath()))) {
            throw new VaultException(real + " was changed by a device at the same moment: nothing was written, read it again");
        }
        store(key, real, plain);
    }

    private void store(byte[] key, String real, byte[] plain) throws IOException {
        String encryptedPath = VaultCrypto.encryptPath(key, real);
        byte[] blob = VaultCrypto.encryptBlob(key, real, plain);
        FileRecord before = storage.getFileInfo(encryptedPath);
        long known = before == null || before.getStampVersion() == null ? 0 : before.getStampVersion();
        long version = Math.max(System.currentTimeMillis(), known + 1);
        long seq = syncService.nextSeq();
        FileRecord record = storage.stamp(
                storage.storeBytes(encryptedPath, blob, null, WRITER, seq, System.currentTimeMillis()),
                version, VaultCrypto.versionMac(key, encryptedPath, HashUtil.sha256(blob), version));
        syncService.clearTombstone(encryptedPath);
        syncService.broadcastFileChange(SyncMessage.FileChanged.builder()
                .path(encryptedPath).hash(record.getHash()).mtime(record.getMtime()).size(record.getSize())
                .seq(seq).deviceId(WRITER)
                .version(record.getStampVersion()).versionMac(record.getStampMac()).build());
    }

    private void erase(byte[] key, Content content) {
        syncService.broadcastFileDelete(syncService.processFileDelete(content.encryptedPath(), WRITER,
                VaultCrypto.deletionProof(key, content.encryptedPath(), content.hash()), content.hash()));
    }

    private String storedHash(String encryptedPath) throws IOException {
        try {
            return HashUtil.sha256(storage.loadBytes(encryptedPath));
        } catch (NoSuchFileException e) {
            return null;
        }
    }

    private static String checkPath(String path) {
        String real = path == null ? "" : path.replace('\\', '/');
        // A device normalizes a path before it writes the file: "./.obsidian/x" must not get past the check below.
        if (Arrays.stream(real.split("/", -1)).anyMatch(name -> name.isBlank() || name.equals(".") || name.equals(".."))) {
            throw new VaultException("invalid vault path: " + real);
        }
        return real;
    }

    /** Plugin code and settings in Obsidian's folder are run and trusted by the app, and an AI drives this. */
    private static String checkWritablePath(String path) {
        String real = checkPath(path);
        String lower = real.toLowerCase(Locale.ROOT);
        if (lower.equals(".obsidian") || lower.startsWith(".obsidian/")) {
            throw new VaultException("the configuration folder is read-only for agents: " + real);
        }
        return real;
    }

    private static String caseless(String path) {
        return Normalizer.normalize(path, Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
    }
}
