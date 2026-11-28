package dev.xiaoman.app

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.charset.StandardCharsets

/**
 * 手术记录写到哪。
 *
 * - 默认：MediaStore 的 `Download/手术txt`，免权限、文件管理器可见
 * - 用户用 SAF 选过目录：直接写到那个目录（可以是根目录下的 `/手术txt`），
 *   授权用 `takePersistableUriPermission` 持久化，重启仍有效
 *
 * 写失败退回默认位置，不让一份记录因为目录失效而丢。
 * 这里直接用 DocumentsContract，不引 androidx.documentfile——少一个依赖。
 */
class RecordExporter(private val context: Context) {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun treeUri(): Uri? = prefs.getString(KEY_TREE, null)?.takeIf { it.isNotBlank() }?.let(Uri::parse)

    /** 记住用户选的目录；传 null 表示恢复默认。 */
    fun setTree(uri: Uri?) {
        val editor = prefs.edit()
        if (uri == null) {
            editor.remove(KEY_TREE)
            editor.remove(KEY_NAME)
        } else {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            runCatching { context.contentResolver.takePersistableUriPermission(uri, flags) }
            editor.putString(KEY_TREE, uri.toString())
            editor.putString(KEY_NAME, displayName(uri).orEmpty())
        }
        editor.apply()
    }

    /** 给界面看的一句话。 */
    fun describe(): String {
        val uri = treeUri() ?: return "默认：Download/${PublicRecordPublisher.FOLDER}"
        val name = prefs.getString(KEY_NAME, null)?.ifBlank { null } ?: displayName(uri)
        return "自定义：${name ?: "已选文件夹"}"
    }

    suspend fun save(displayName: String, content: String): String? = withContext(Dispatchers.IO) {
        val bytes = content.toByteArray(StandardCharsets.UTF_8)
        val uri = treeUri()
        if (uri != null) {
            writeToTree(uri, displayName, bytes)?.let { return@withContext it }
        }
        // 没选目录、或目录失效：退回默认位置
        PublicRecordPublisher(context).publish(displayName, content)
            ?: writeToDownloadFallback(displayName, bytes)
    }

    private fun writeToTree(treeUri: Uri, base: String, bytes: ByteArray): String? = runCatching {
        val resolver = context.contentResolver
        val parentId = DocumentsContract.getTreeDocumentId(treeUri)
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentId)
        findChild(treeUri, parentId, "$base.txt")?.let { runCatching { DocumentsContract.deleteDocument(resolver, it) } }
        val created = DocumentsContract.createDocument(resolver, parentUri, "text/plain", "$base.txt") ?: return null
        resolver.openOutputStream(created)?.use { it.write(bytes) } ?: return null
        val folder = displayName(parentUri) ?: "所选目录"
        "${folder}/${displayName(created) ?: "$base.txt"}"
    }.getOrNull()

    private fun findChild(treeUri: Uri, parentId: String, name: String): Uri? = runCatching {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
        context.contentResolver.query(
            children,
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null, null, null,
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                if (cursor.getString(1) == name) {
                    return DocumentsContract.buildDocumentUriUsingTree(treeUri, cursor.getString(0))
                }
            }
        }
        null
    }.getOrNull()

    private fun displayName(uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull()

    /** MediaStore 不可用时的最后退路（一般用不到）。 */
    private fun writeToDownloadFallback(base: String, bytes: ByteArray): String? = runCatching {
        val dir = java.io.File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            PublicRecordPublisher.FOLDER,
        )
        if (!dir.isDirectory && !dir.mkdirs()) return null
        val file = java.io.File(dir, "$base.txt")
        file.writeBytes(bytes)
        "内部存储/Download/${PublicRecordPublisher.FOLDER}/$base.txt"
    }.getOrNull()

    companion object {
        private const val PREFS = "record_export"
        private const val KEY_TREE = "tree_uri"
        private const val KEY_NAME = "tree_name"
    }
}
