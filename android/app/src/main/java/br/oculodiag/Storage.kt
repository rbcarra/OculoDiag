package br.oculodiag

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File

/**
 * Os exames são montados numa pasta do app (onde o OpenCV consegue gravar
 * pelo caminho) e, prontos, copiados para Documentos/OculoDiag/<pasta>, que
 * aparece no gerenciador de arquivos e no computador (cabo USB). A cópia
 * local é apagada depois de copiada.
 */
object Storage {
    const val PUBLIC_DIR = "OculoDiag"

    fun workRoot(ctx: Context): File =
        File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "exames").apply { mkdirs() }

    private fun mime(name: String) = when (name.substringAfterLast('.').lowercase()) {
        "png" -> "image/png"
        "pdf" -> "application/pdf"
        "html" -> "text/html"
        "json" -> "application/json"
        "csv" -> "text/csv"
        "avi" -> "video/x-msvideo"
        "mp4" -> "video/mp4"
        else -> "application/octet-stream"
    }

    /** Resultado da cópia: onde ficou e o Uri de cada arquivo (caminho relativo -> Uri). */
    class Exported(val display: String, val uris: Map<String, Uri>)

    /** Copia `folder` para Documentos/OculoDiag. Devolve null se falhar (a pasta
     *  local fica intacta). */
    fun export(ctx: Context, folder: File): Exported? {
        val resolver = ctx.contentResolver
        val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uris = LinkedHashMap<String, Uri>()
        try {
            for (f in folder.walkTopDown().filter { it.isFile }) {
                val rel = f.relativeTo(folder).path
                val sub = rel.substringBeforeLast('/', "")
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, f.name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime(f.name))
                    put(MediaStore.MediaColumns.RELATIVE_PATH,
                        "${Environment.DIRECTORY_DOCUMENTS}/$PUBLIC_DIR/${folder.name}" + (if (sub.isEmpty()) "" else "/$sub"))
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = resolver.insert(collection, values) ?: throw java.io.IOException("não criou ${f.name}")
                resolver.openOutputStream(uri)!!.use { out -> f.inputStream().use { it.copyTo(out) } }
                resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                uris[rel] = uri
            }
        } catch (ex: Exception) {
            Log.w("OculoDiag", "exportar ${folder.name}: $ex")
            return null
        }
        folder.deleteRecursively()
        return Exported("Documentos/$PUBLIC_DIR/${folder.name}", uris)
    }

    /** Abre Documentos/OculoDiag no gerenciador de arquivos. Devolve false se
     *  o aparelho não tiver um app que abra pastas assim. */
    fun openFolder(ctx: Context): Boolean {
        val uri = android.provider.DocumentsContract.buildDocumentUri(
            "com.android.externalstorage.documents", "primary:${Environment.DIRECTORY_DOCUMENTS}/$PUBLIC_DIR")
        for (type in listOf(android.provider.DocumentsContract.Document.MIME_TYPE_DIR, "resource/folder")) {
            val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, type)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                ctx.startActivity(i)
                return true
            } catch (ex: Exception) {
                Log.w("OculoDiag", "abrir pasta ($type): $ex")
            }
        }
        return false
    }

    fun open(ctx: Context, uri: Uri, mime: String) {
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            ctx.startActivity(Intent.createChooser(i, "Abrir com").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (ex: Exception) {
            Log.w("OculoDiag", "abrir: $ex")
        }
    }

    fun share(ctx: Context, uris: List<Uri>, mime: String) {
        if (uris.isEmpty()) return
        val i = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
        else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
        i.type = mime
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        ctx.startActivity(Intent.createChooser(i, "Compartilhar").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
