package com.helios.mobile.data.local.llm

import android.content.Context
import android.net.Uri
import android.os.StatFs
import android.provider.OpenableColumns
import com.helios.mobile.domain.llm.StorageAvailability
import java.io.File
import java.io.InputStream

/**
 * Metadata and stream opened from a user-selected source URI (e.g., SAF file picker).
 */
data class OpenedModelSource(
    val displayName: String?,
    val sizeBytes: Long?,
    val inputStream: InputStream,
)

/**
 * Decouples Android [android.content.ContentResolver] URI opening so model import logic can be
 * tested deterministically on the JVM as well as on physical Android devices.
 */
interface ModelSourceOpener {
    fun openSource(uriString: String): OpenedModelSource?
}

/**
 * Queries free space on the filesystem hosting private model storage.
 */
interface StorageSpaceChecker {
    fun checkSpace(directory: File, requiredBytes: Long): StorageAvailability
}

class ContentResolverModelSourceOpener(
    context: Context,
) : ModelSourceOpener {

    private val contentResolver = context.applicationContext.contentResolver

    override fun openSource(uriString: String): OpenedModelSource? {
        val uri = Uri.parse(uriString)
        var displayName: String? = null
        var sizeBytes: Long? = null

        contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIndex >= 0 && !cursor.isNull(nameIndex)) {
                    displayName = cursor.getString(nameIndex)
                }
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                    sizeBytes = cursor.getLong(sizeIndex)
                }
            }
        }

        val inputStream = contentResolver.openInputStream(uri) ?: return null
        return OpenedModelSource(
            displayName = displayName,
            sizeBytes = sizeBytes,
            inputStream = inputStream,
        )
    }
}

class StatFsStorageSpaceChecker : StorageSpaceChecker {

    override fun checkSpace(directory: File, requiredBytes: Long): StorageAvailability {
        val existingPath = resolveExistingPath(directory)
        val statFs = StatFs(existingPath.absolutePath)
        val availableBytes = statFs.availableBytes
        val totalBytes = statFs.totalBytes
        return StorageAvailability(
            availableBytes = availableBytes,
            totalBytes = totalBytes,
            requiredBytes = requiredBytes,
            hasSufficientSpace = availableBytes >= requiredBytes,
        )
    }

    private fun resolveExistingPath(directory: File): File {
        if (!directory.exists()) {
            directory.mkdirs()
        }
        var candidate: File? = directory
        while (candidate != null && !candidate.exists()) {
            candidate = candidate.parentFile
        }
        return candidate ?: directory
    }
}
