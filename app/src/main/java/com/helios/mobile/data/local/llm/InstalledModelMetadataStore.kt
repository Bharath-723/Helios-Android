package com.helios.mobile.data.local.llm

import com.helios.mobile.domain.llm.ChecksumStatus
import com.helios.mobile.domain.llm.InstalledLocalModel
import com.helios.mobile.domain.llm.LocalModelSpec
import com.helios.mobile.domain.llm.Sha256Checksum
import com.helios.mobile.domain.llm.Sha256Input
import java.io.File
import java.util.Properties

/**
 * Persists verified local model metadata in a lightweight UTF-8 properties file alongside the
 * `.litertlm` artifact in private app storage. Uses standard JDK [Properties] so no Android `org.json`
 * runtime dependency is needed in JVM unit tests and no Room schema migration is required.
 */
class InstalledModelMetadataStore(
    private val modelsDir: File,
) {

    fun metadataFile(modelId: String): File = File(modelsDir, "$modelId.meta.properties")

    fun write(model: InstalledLocalModel) {
        if (!modelsDir.exists()) {
            modelsDir.mkdirs()
        }
        val properties = Properties().apply {
            setProperty(KEY_MODEL_ID, model.spec.modelId)
            setProperty(KEY_FILE_NAME, model.spec.fileName)
            setProperty(KEY_FILE_SIZE_BYTES, model.fileSizeBytes.toString())
            setProperty(KEY_SHA256, model.sha256)
            setProperty(KEY_EXPECTED_SHA256, model.expectedSha256.orEmpty())
            setProperty(KEY_CHECKSUM_STATUS, model.checksumStatus.name)
            setProperty(KEY_IMPORTED_AT_MILLIS, model.importedAtMillis.toString())
        }
        val metaFile = metadataFile(model.spec.modelId)
        val tempMetaFile = File(modelsDir, "${model.spec.modelId}.meta.properties.tmp")
        try {
            tempMetaFile.outputStream().bufferedWriter(Charsets.UTF_8).use { writer ->
                properties.store(writer, "HELIOS local model metadata")
            }
            replaceFileAtomically(tempMetaFile, metaFile)
        } finally {
            if (tempMetaFile.exists()) {
                tempMetaFile.delete()
            }
        }
    }

    fun read(spec: LocalModelSpec, modelFile: File): InstalledLocalModel? {
        val metaFile = metadataFile(spec.modelId)
        if (!metaFile.isFile) return null

        val properties = Properties()
        return runCatching {
            metaFile.inputStream().bufferedReader(Charsets.UTF_8).use { reader ->
                properties.load(reader)
            }
            val modelId = properties.getProperty(KEY_MODEL_ID)?.takeIf { it == spec.modelId } ?: return null
            val fileName = properties.getProperty(KEY_FILE_NAME)?.takeIf { it == spec.fileName } ?: return null
            val fileSizeBytes = properties.getProperty(KEY_FILE_SIZE_BYTES)?.toLongOrNull()
                ?.takeIf { it > 0L } ?: return null
            val sha256 = (Sha256Checksum.parseOptional(properties.getProperty(KEY_SHA256)) as? Sha256Input.Valid)
                ?.normalizedHex ?: return null
            val rawExpected = properties.getProperty(KEY_EXPECTED_SHA256)
            val expectedSha256 = when (val parsed = Sha256Checksum.parseOptional(rawExpected)) {
                Sha256Input.NotProvided -> null
                is Sha256Input.Valid -> parsed.normalizedHex
                is Sha256Input.Invalid -> return null
            }
            val checksumStatus = properties.getProperty(KEY_CHECKSUM_STATUS)
                ?.let { runCatching { ChecksumStatus.valueOf(it) }.getOrNull() }
                ?: return null
            val importedAtMillis = properties.getProperty(KEY_IMPORTED_AT_MILLIS)?.toLongOrNull()
                ?: return null

            if (modelId != spec.modelId || fileName != spec.fileName) return null
            if (checksumStatus == ChecksumStatus.MATCHED_EXPECTED && expectedSha256 == null) return null

            InstalledLocalModel(
                spec = spec,
                filePath = modelFile.absolutePath,
                fileSizeBytes = fileSizeBytes,
                sha256 = sha256,
                expectedSha256 = expectedSha256,
                checksumStatus = checksumStatus,
                importedAtMillis = importedAtMillis,
            )
        }.getOrNull()
    }

    fun delete(modelId: String) {
        val file = metadataFile(modelId)
        if (file.exists()) {
            file.delete()
        }
    }

    companion object {
        private const val KEY_MODEL_ID = "model_id"
        private const val KEY_FILE_NAME = "file_name"
        private const val KEY_FILE_SIZE_BYTES = "file_size_bytes"
        private const val KEY_SHA256 = "sha256"
        private const val KEY_EXPECTED_SHA256 = "expected_sha256"
        private const val KEY_CHECKSUM_STATUS = "checksum_status"
        private const val KEY_IMPORTED_AT_MILLIS = "imported_at_millis"
    }
}
