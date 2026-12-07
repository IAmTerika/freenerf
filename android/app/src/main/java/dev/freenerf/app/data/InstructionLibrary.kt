package dev.freenerf.app.data

import android.content.Context
import java.io.File
import java.io.IOException
import java.util.UUID

data class InstructionDocument(
    val id: String,
    val name: String,
    val markdown: String,
)

class InstructionLibrary(context: Context) {
    private val directory = File(context.applicationContext.filesDir, "agent-instructions")

    fun list(): List<InstructionDocument> {
        ensureDirectory()
        val files = directory.listFiles { file -> file.isFile && file.extension == "md" }
            ?: throw IOException("Could not list instruction files.")
        val totalBytes = files.sumOf { it.length() }
        if (totalBytes > MAX_TOTAL_BYTES) {
            throw IOException("Combined Markdown instruction files must be ${MAX_TOTAL_BYTES / 1024} KB or smaller.")
        }
        return files.map(::readDocument).sortedBy { it.name.lowercase() }
    }

    fun save(id: String?, name: String, markdown: String): InstructionDocument {
        val safeName = name.trim().replace(Regex("\\s+"), " ")
        require(safeName.isNotBlank()) { "Enter a name for this instruction file." }
        require(safeName.length <= MAX_NAME_LENGTH) {
            "Names must be $MAX_NAME_LENGTH characters or fewer."
        }
        ensureDirectory()
        val fileId = id?.also(::validateId) ?: UUID.randomUUID().toString()
        val target = File(directory, "$fileId.md")
        if (id != null && !target.isFile) {
            throw IOException("This instruction file no longer exists.")
        }
        val document = InstructionDocument(fileId, safeName, markdown.trim())
        val content = encode(document)
        require(content.toByteArray(Charsets.UTF_8).size <= MAX_FILE_BYTES) {
            "Each Markdown file must be ${MAX_FILE_BYTES / 1024} KB or smaller."
        }
        val existingBytes = directory.listFiles { file ->
            file.isFile && file.extension == "md" && file.nameWithoutExtension != fileId
        }?.sumOf { it.length() } ?: throw IOException("Could not list instruction files.")
        require(existingBytes + content.toByteArray(Charsets.UTF_8).size <= MAX_TOTAL_BYTES) {
            "Combined Markdown instruction files must be ${MAX_TOTAL_BYTES / 1024} KB or smaller."
        }
        val temporary = File(directory, "$fileId.${UUID.randomUUID()}.tmp")
        try {
            temporary.writeText(content, Charsets.UTF_8)
            if (!temporary.renameTo(target)) {
                throw IOException("Could not save the instruction file.")
            }
        } finally {
            if (temporary.exists()) temporary.delete()
        }
        return document
    }

    fun delete(id: String) {
        validateId(id)
        val file = File(directory, "$id.md")
        if (!file.isFile || !file.delete()) {
            throw IOException("Could not delete this instruction file.")
        }
    }

    private fun ensureDirectory() {
        if (!directory.exists() && !directory.mkdirs()) {
            throw IOException("Could not create the private instruction folder.")
        }
        if (!directory.isDirectory) {
            throw IOException("The private instruction path is not a folder.")
        }
    }

    private fun readDocument(file: File): InstructionDocument {
        if (file.length() > MAX_FILE_BYTES) {
            throw IOException("${file.name} exceeds the supported Markdown file size.")
        }
        val source = file.readText(Charsets.UTF_8)
        val firstLineEnd = source.indexOf('\n').takeIf { it >= 0 } ?: source.length
        val firstLine = source.substring(0, firstLineEnd).removeSuffix("\r")
        val name = firstLine.removePrefix("# ").takeIf {
            firstLine.startsWith("# ") && it.isNotBlank()
        } ?: file.nameWithoutExtension
        val markdown = if (firstLine.startsWith("# ")) {
            source.substring(firstLineEnd).trimStart('\r', '\n')
        } else {
            source
        }
        return InstructionDocument(file.nameWithoutExtension, name, markdown)
    }

    private fun encode(document: InstructionDocument): String =
        buildString {
            append("# ")
            append(document.name.replace('\n', ' ').replace('\r', ' '))
            append("\n\n")
            append(document.markdown)
            append('\n')
        }

    private fun validateId(id: String) {
        require(id.matches(ID_PATTERN)) { "Invalid instruction file identifier." }
    }

    private companion object {
        const val MAX_NAME_LENGTH = 80
        const val MAX_FILE_BYTES = 256 * 1024
        const val MAX_TOTAL_BYTES = 512 * 1024
        val ID_PATTERN = Regex("[0-9a-fA-F-]{36}")
    }
}
