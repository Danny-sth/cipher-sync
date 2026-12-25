package com.vaultsync.mcp;

import com.vaultsync.crypto.VaultCrypto;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpTool.McpAnnotations;
import org.springframework.ai.mcp.annotation.McpToolParam;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/** The notes as an AI agent sees them, over MCP. They answer only while {@link AgentAccess} is open. */
@Component
@RequiredArgsConstructor
@Slf4j
public class VaultMcpTools {

    private static final String NOTE = "Vault path of the note, e.g. \"Projects/Roadmap.md\"";
    private static final String FILE = "Vault path with extension, e.g. \"Attachments/2026-09-23.jpg\"";
    private static final String PREFIX = "Only paths that begin with this, e.g. \"Projects/\", or the whole path of one note";

    private final VaultNotes notes;

    @McpTool(name = "vault_read", title = "Read a note",
            description = "Read a note of the Obsidian vault. Path is the real vault path, e.g. \"Projects/Roadmap.md\".",
            annotations = @McpAnnotations(title = "Read a note", readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public CallToolResult read(
            @McpToolParam(description = NOTE) String path,
            @McpToolParam(required = false, description = "First line to read, counted from 1: for a long note that came back cut, or a line that vault_search named") Integer from_line,
            @McpToolParam(required = false, description = "How many lines to read, e.g. 300. The answer then begins with which lines of how many it holds") Integer lines) {
        return answer(() -> {
            String note = new String(notes.read(path), StandardCharsets.UTF_8);
            if (from_line == null && lines == null) return note;
            if (from_line != null && from_line < 1 || lines != null && lines < 1) throw new VaultException("`from_line` and `lines` begin at 1");
            String[] all = note.split("\n", -1);
            int first = from_line == null ? 1 : from_line;
            if (first > all.length) throw new VaultException("the note has " + all.length + " lines, there is no line " + first);
            int last = lines == null ? all.length : (int) Math.min(all.length, first - 1L + lines);
            return "[lines " + first + "-" + last + " of " + all.length + "]\n" + String.join("\n", Arrays.copyOfRange(all, first - 1, last));
        });
    }

    @McpTool(name = "vault_write", title = "Write a note",
            description = "Write (create or overwrite) a note of the Obsidian vault. It syncs to all devices.",
            annotations = @McpAnnotations(title = "Write a note", readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = false))
    public CallToolResult write(
            @McpToolParam(description = NOTE) String path,
            @McpToolParam(description = "The whole new text of the note") String content) {
        return answer(() -> stored(path, content.getBytes(StandardCharsets.UTF_8)));
    }

    @McpTool(name = "vault_write_file", title = "Write a binary file",
            description = "Write a binary file (screenshot, image, pdf) into the Obsidian vault. Content is base64: the caller reads the file itself, so raw bytes never travel through a model context. Synced to all devices.",
            annotations = @McpAnnotations(title = "Write a binary file", readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = false))
    public CallToolResult writeFile(
            @McpToolParam(description = FILE) String path,
            @McpToolParam(description = "File bytes, base64") String content_base64) {
        return answer(() -> {
            byte[] bytes;
            try {
                bytes = Base64.getMimeDecoder().decode(content_base64);
            } catch (IllegalArgumentException e) {
                throw new VaultException("content_base64 is not base64");
            }
            if (bytes.length == 0) throw new VaultException("empty file: " + path);
            return stored(path, bytes);
        });
    }

    @McpTool(name = "vault_read_file", title = "Read a binary file",
            description = "Read a binary file (image, pdf) of the Obsidian vault as base64, the counterpart of vault_write_file. For services that forward the bytes themselves (e.g. send an attachment to a chat); not for model context.",
            annotations = @McpAnnotations(title = "Read a binary file", readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public CallToolResult readFile(@McpToolParam(description = FILE) String path) {
        return answer(() -> Base64.getEncoder().encodeToString(notes.read(path)));
    }

    @McpTool(name = "vault_append", title = "Append to a note",
            description = "Append text to a note of the vault (creates it if missing).",
            annotations = @McpAnnotations(title = "Append to a note", readOnlyHint = false, destructiveHint = false, idempotentHint = false, openWorldHint = false))
    public CallToolResult append(
            @McpToolParam(description = NOTE) String path,
            @McpToolParam(description = "Text added to the end, as it is: begin it with a line break when it needs one") String content) {
        return answer(() -> "ok: " + path + " (now " + notes.append(path, content.getBytes(StandardCharsets.UTF_8)) + " bytes)");
    }

    @McpTool(name = "vault_edit", title = "Edit a note",
            description = "Edit a note by EXACT string replacement: only the matched fragment changes, the rest of the note stays as it is. This is the tool for changes to existing notes (vault_write overwrites everything). old_string must match the note verbatim (read it first with vault_read); if it is not unique, extend it or pass replace_all=true.",
            annotations = @McpAnnotations(title = "Edit a note", readOnlyHint = false, destructiveHint = true, idempotentHint = false, openWorldHint = false))
    public CallToolResult edit(
            @McpToolParam(description = NOTE) String path,
            @McpToolParam(description = "Exact existing fragment to replace (verbatim match)") String old_string,
            @McpToolParam(description = "Replacement text (empty string deletes the fragment)") String new_string,
            @McpToolParam(required = false, description = "Replace every occurrence (default false: old_string must be unique)") Boolean replace_all) {
        return answer(() -> {
            if (old_string.isEmpty()) throw new VaultException("old_string is empty");
            if (old_string.equals(new_string)) throw new VaultException("old_string and new_string are identical: nothing to change");
            int[] count = new int[1];
            int size = notes.edit(path, text -> {
                for (int at = text.indexOf(old_string); at >= 0; at = text.indexOf(old_string, at + old_string.length())) count[0]++;
                if (count[0] == 0) throw new VaultException("old_string not found in " + path);
                if (count[0] > 1 && !Boolean.TRUE.equals(replace_all)) {
                    throw new VaultException("old_string is not unique (" + count[0] + " matches): extend the fragment or pass replace_all=true");
                }
                return text.replace(old_string, new_string);
            });
            return "ok: " + path + ": " + count[0] + " replacement(s), now " + size + " bytes. The rest of the note is untouched.";
        });
    }

    @McpTool(name = "vault_move", title = "Move or rename a note",
            description = "Move or rename one note or file of the Obsidian vault, on the server and on every device. The text stays as it is, and a file already at the new path is never overwritten. Links to the note in other notes are not rewritten: a link by name, [[Roadmap]], goes on working when only the folder changes; after a new name, find the links with vault_search and correct them with vault_edit.",
            annotations = @McpAnnotations(title = "Move or rename a note", readOnlyHint = false, destructiveHint = false, idempotentHint = false, openWorldHint = false))
    public CallToolResult move(
            @McpToolParam(description = "Current vault path, e.g. \"Inbox/Roadmap.md\"") String from,
            @McpToolParam(description = "Whole new vault path with the name and the extension, e.g. \"Projects/Roadmap 2027.md\". Folders that do not exist are created") String to) {
        return answer(() -> {
            notes.move(from, to);
            return "ok: " + from + " is now " + to;
        });
    }

    @McpTool(name = "vault_delete", title = "Delete a note",
            description = "Delete a note of the Obsidian vault, on the server and on every device.",
            annotations = @McpAnnotations(title = "Delete a note", readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = false))
    public CallToolResult delete(@McpToolParam(description = NOTE) String path) {
        return answer(() -> {
            notes.delete(path);
            return "deleted: " + path;
        });
    }

    @McpTool(name = "vault_list", title = "List notes",
            description = "List paths of the vault, optionally only those that begin with a prefix like \"Coding/\". With `since` (Unix ms), only what was modified after that time, newest first: use it to see what changed. For an overview of the vault, or to count notes, use `folders`: the whole list is long.",
            annotations = @McpAnnotations(title = "List notes", readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public CallToolResult list(
            @McpToolParam(required = false, description = PREFIX) String prefix,
            @McpToolParam(required = false, description = "Only notes modified after this moment, Unix time in milliseconds") Long since,
            @McpToolParam(required = false, description = "Instead of paths, every folder with the number of notes in it, subfolders included") Boolean folders) {
        return answer(() -> {
            List<String> found;
            if (Boolean.TRUE.equals(folders)) {
                if (since != null) throw new VaultException("`folders` counts the whole vault or a prefix of it, not what changed: leave out `since`");
                found = notes.folders(prefix).stream()
                        .map(f -> f.path() + " " + f.notes() + " notes" + (f.other() == 0 ? "" : ", " + f.other() + " other files")).toList();
            } else {
                found = notes.list(prefix, since).stream().map(VaultNotes.Note::path).toList();
            }
            return found.isEmpty() ? "(empty)" : String.join("\n", found);
        });
    }

    @McpTool(name = "vault_search", title = "Search notes",
            description = "Search the names and the text of the notes. Finds the notes that hold ALL the words of the query, in any grammatical form (Russian and English), best first, each with its best lines as path:line: text. Give the few words that matter, not a whole question; put an exact phrase in \"quotes\". No result: use fewer words or synonyms. With the whole path of a note as `prefix`, searches inside that note.",
            annotations = @McpAnnotations(title = "Search notes", readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public CallToolResult search(
            @McpToolParam(description = "Words to look for, e.g. \"backup server\"") String query,
            @McpToolParam(required = false, description = PREFIX) String prefix) {
        return answer(() -> {
            NoteSearch.Result result = notes.search(query, prefix);
            if (result.hits().isEmpty()) return "no note holds all of these words";
            String lines = result.hits().stream().map(VaultMcpTools::told).collect(Collectors.joining("\n"));
            long left = result.total() - result.hits().size();
            return left <= 0 ? lines : lines + "\n(" + left + " more notes hold these words: add a word or a prefix to narrow it)";
        });
    }

    private static String told(NoteSearch.Hit hit) {
        if (hit.lines().isEmpty()) return hit.path() + " (found by its name)";
        return hit.lines().stream().map(line -> hit.path() + ":" + line.number() + ": " + line.text()).collect(Collectors.joining("\n"));
    }

    private String stored(String path, byte[] bytes) {
        notes.write(path, bytes);
        return "ok: " + path + " (" + bytes.length + " bytes)";
    }

    /** A refusal goes to the agent as it is. Anything else is logged by its type alone: a message could hold a real path. */
    private static CallToolResult answer(Supplier<String> work) {
        try {
            return CallToolResult.builder().addTextContent(work.get()).isError(false).build();
        } catch (VaultException e) {
            return CallToolResult.builder().addTextContent(e.getMessage()).isError(true).build();
        } catch (VaultCrypto.UndecryptableException e) {
            return CallToolResult.builder().addTextContent("this file does not open with the vault key").isError(true).build();
        } catch (RuntimeException e) {
            log.error("MCP tool failed: {} at {}", e.getClass().getName(), e.getStackTrace().length == 0 ? "?" : e.getStackTrace()[0]);
            return CallToolResult.builder().addTextContent("the server could not do this").isError(true).build();
        }
    }
}
