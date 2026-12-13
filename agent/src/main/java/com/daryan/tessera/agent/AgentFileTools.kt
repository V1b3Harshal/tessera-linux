// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import com.daryan.tessera.core.Permissions

internal fun registerFileTools(bridge: AgentBridge) {
    val add = ToolRegistrar(bridge)

    // ---- files ----------------------------------------------------------------------------

    add(
        "files.list",
        "files",
        "List a phone folder",
        "Lists a folder in Android's shared storage (or Tessera's diagnostics folder). Paths are Android paths, not container paths.",
        objectSchema(
            JSONObject()
                .put("path", stringProperty("Absolute path, e.g. /sdcard/Download.", default = "/sdcard"))
                .put("limit", integerProperty("Maximum entries (default 200, max 2000).", 200)),
        ),
        readOnly = true,
    ) { args, _ ->
        val file = allowedFile(bridge, args.optionalString("path") ?: "/sdcard")
        if (!file.exists()) throw IllegalArgumentException("No such folder: ${file.path}")
        if (!file.isDirectory) throw IllegalArgumentException("Not a folder: ${file.path}")
        val limit = args.optInt("limit", 200).coerceIn(1, 2000)
        // listFiles() is null when Android denies the read. Returning an empty listing here
        // would look like an empty folder, so say what happened instead.
        val entries = (file.listFiles() ?: throw IllegalStateException(storageDenied("read", file.path)))
            .sortedWith(compareByDescending<File> { it.isDirectory }.thenBy { it.name.lowercase() })
        JSONObject()
            .put("path", file.path)
            .put("count", entries.size)
            .put(
                "entries",
                JSONArray().also { out ->
                    entries.take(limit).forEach { f ->
                        out.put(
                            JSONObject()
                                .put("name", f.name)
                                .put("path", f.path)
                                .put("directory", f.isDirectory)
                                .put("size", if (f.isFile) f.length() else JSONObject.NULL)
                                .put("modified", f.lastModified()),
                        )
                    }
                },
            )
    }

    add(
        "files.read",
        "files",
        "Read a phone file",
        "Reads a file in Android's shared storage. Text by default; set base64 for binary.",
        objectSchema(
            JSONObject()
                .put("path", stringProperty("Absolute Android path."))
                .put("maxBytes", integerProperty("Read at most this many bytes (default 131072).", 131_072))
                .put("base64", booleanProperty("Return bytes as base64 instead of text.", false)),
            required = listOf("path"),
        ),
        readOnly = true,
    ) { args, _ ->
        val file = allowedFile(bridge, args.requireString("path"))
        if (!file.isFile) throw IllegalArgumentException("Not a file: ${file.path}")
        val max = args.optInt("maxBytes", 131_072).coerceIn(1, 8_000_000)
        val bytes = try {
            file.inputStream().use { input ->
                val buffer = ByteArray(max)
                var read = 0
                while (read < max) {
                    val n = input.read(buffer, read, max - read)
                    if (n < 0) break
                    read += n
                }
                buffer.copyOf(read)
            }
        } catch (e: java.io.IOException) {
            throw IllegalStateException(
                if (!file.canRead()) storageDenied("read", file.path)
                else "Couldn't read ${file.path}: ${e.message}",
            )
        }
        val base64 = args.optBoolean("base64", false)
        JSONObject()
            .put("path", file.path)
            .put("size", file.length())
            .put("truncated", file.length() > bytes.size)
            .put(
                if (base64) "base64" else "text",
                if (base64) Base64.encodeToString(bytes, Base64.NO_WRAP)
                else bytes.toString(Charsets.UTF_8),
            )
    }

    add(
        "files.write",
        "files",
        "Write a phone file",
        "Writes a file in Android's shared storage, creating folders as needed. Text by default; set base64 for binary.",
        objectSchema(
            JSONObject()
                .put("path", stringProperty("Absolute Android path."))
                .put("content", stringProperty("The text or base64 content."))
                .put("base64", booleanProperty("Content is base64.", false))
                .put("append", booleanProperty("Append instead of replacing.", false)),
            required = listOf("path", "content"),
        ),
        destructive = true,
    ) { args, _ ->
        val file = allowedFile(bridge, args.requireString("path"))
        // An empty string is content, not a missing argument: it truncates the file.
        val content = if (args.has("content")) args.optString("content")
        else throw IllegalArgumentException("content is required")
        val bytes = if (args.optBoolean("base64", false)) Base64.decode(content, Base64.DEFAULT)
        else content.toByteArray()
        withContext(Dispatchers.IO) {
            try {
                file.parentFile?.mkdirs()
                if (args.optBoolean("append", false)) file.appendBytes(bytes) else file.writeBytes(bytes)
            } catch (e: java.io.IOException) {
                throw IllegalStateException(storageDenied("write", file.path))
            }
        }
        JSONObject().put("path", file.path).put("bytes", bytes.size)
    }

    add(
        "files.stat",
        "files",
        "Inspect a phone path",
        "Type, size, timestamps, permissions and symlink target for one path in shared storage.",
        objectSchema(
            JSONObject().put("path", stringProperty("Absolute Android path.")),
            required = listOf("path"),
        ),
        readOnly = true,
    ) { args, _ ->
        val file = allowedFile(bridge, args.requireString("path"))
        JSONObject()
            .put("path", file.path)
            .put("exists", file.exists())
            .put("type", when {
                file.isDirectory -> "directory"
                file.isFile -> "file"
                file.exists() -> "other"
                else -> "missing"
            })
            .put("size", if (file.exists()) file.length() else JSONObject.NULL)
            .put("modified", if (file.exists()) file.lastModified() else JSONObject.NULL)
            .put("readable", file.canRead())
            .put("writable", file.canWrite())
            .put("symlink", if (java.nio.file.Files.isSymbolicLink(file.toPath())) file.canonicalPath else JSONObject.NULL)
    }

    add(
        "files.delete",
        "files",
        "Delete a phone path",
        "Deletes a file or folder in shared storage. A folder needs recursive=true, so a typo can't empty a directory.",
        objectSchema(
            JSONObject()
                .put("path", stringProperty("Absolute Android path."))
                .put("recursive", booleanProperty("Delete a folder and everything in it.", false)),
            required = listOf("path"),
        ),
        destructive = true,
    ) { args, _ ->
        val file = allowedFile(bridge, args.requireString("path"))
        if (!file.exists()) throw IllegalArgumentException("Nothing at ${file.path}")
        if (file.isDirectory && !args.optBoolean("recursive", false)) {
            throw IllegalArgumentException("${file.path} is a folder; pass recursive=true")
        }
        val deleted = withContext(Dispatchers.IO) { file.deleteRecursively() }
        if (!deleted) throw IllegalStateException(storageDenied("delete", file.path))
        JSONObject().put("deleted", file.path)
    }

    add(
        "files.move",
        "files",
        "Move or rename a phone path",
        "Moves a file or folder inside shared storage, creating the destination's parents. Fails instead of overwriting unless overwrite=true.",
        objectSchema(
            JSONObject()
                .put("from", stringProperty("Absolute source path."))
                .put("to", stringProperty("Absolute destination path."))
                .put("overwrite", booleanProperty("Replace the destination if it exists.", false)),
            required = listOf("from", "to"),
        ),
        destructive = true,
    ) { args, _ ->
        val from = allowedFile(bridge, args.requireString("from"))
        val to = allowedFile(bridge, args.requireString("to"))
        if (!from.exists()) throw IllegalArgumentException("Nothing at ${from.path}")
        if (to.exists() && !args.optBoolean("overwrite", false)) {
            throw IllegalArgumentException("${to.path} exists; pass overwrite=true")
        }
        withContext(Dispatchers.IO) {
            to.parentFile?.mkdirs()
            if (to.exists()) to.deleteRecursively()
            if (!from.renameTo(to)) {
                from.copyRecursively(to, overwrite = true)
                from.deleteRecursively()
            }
        }
        JSONObject().put("from", from.path).put("to", to.path)
    }

    add(
        "files.search",
        "files",
        "Find files by name",
        "Walks shared storage (or one folder) and returns paths whose name contains the query. Case-insensitive; stops at limit.",
        objectSchema(
            JSONObject()
                .put("path", stringProperty("Folder to start from.", default = "/sdcard"))
                .put("query", stringProperty("Text to find in the name."))
                .put("maxDepth", integerProperty("How deep to walk (default 6).", 6))
                .put("limit", integerProperty("Maximum results (default 100, max 500).", 100)),
            required = listOf("query"),
        ),
        readOnly = true,
    ) { args, _ ->
        val start = allowedFile(bridge, args.optionalString("path") ?: "/sdcard")
        val query = args.requireString("query").lowercase()
        val depth = args.optInt("maxDepth", 6).coerceIn(1, 20)
        val limit = args.optInt("limit", 100).coerceIn(1, 500)
        val found = JSONArray()
        withContext(Dispatchers.IO) {
            fun walk(dir: File, level: Int) {
                if (found.length() >= limit || level > depth) return
                val children = runCatching { dir.listFiles() }.getOrNull() ?: return
                for (child in children) {
                    if (found.length() >= limit) return
                    if (child.name.lowercase().contains(query)) {
                        found.put(
                            JSONObject()
                                .put("path", child.path)
                                .put("directory", child.isDirectory)
                                .put("size", if (child.isFile) child.length() else JSONObject.NULL),
                        )
                    }
                    if (child.isDirectory && !child.name.startsWith(".")) walk(child, level + 1)
                }
            }
            walk(start, 1)
        }
        JSONObject().put("path", start.path).put("query", query).put("count", found.length()).put("results", found)
    }
}

/** Resolves [path] and refuses anything outside the folders agents may touch. */
private fun allowedFile(bridge: AgentBridge, path: String): File {
    val file = File(path)
    if (!file.isAbsolute) throw IllegalArgumentException("Path must be absolute: $path")
    val canonical = runCatching { file.canonicalFile }.getOrElse { file.absoluteFile }
    val roots = listOf(
        "/sdcard",
        "/storage/emulated/0",
        "/storage/self/primary",
        bridge.container.diagnostics.dir.path,
    ).map { runCatching { File(it).canonicalPath }.getOrDefault(it) }
    val allowed = roots.any { root -> canonical.path == root || canonical.path.startsWith("$root/") }
    if (!allowed) throw IllegalArgumentException("Outside shared storage: $path")
    return canonical
}

/** One message for a denied shared-storage call, saying where access is granted. */
private fun storageDenied(action: String, path: String): String =
    "storage_permission_denied: Tessera can't $action $path. " +
        "Grant storage access in Settings › Apps › Tessera › Permissions › Files and media."
