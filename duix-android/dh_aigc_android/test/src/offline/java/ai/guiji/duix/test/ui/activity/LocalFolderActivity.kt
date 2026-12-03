package ai.guiji.duix.test.ui.activity

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors
import java.util.zip.ZipInputStream

class LocalFolderActivity : AppCompatActivity() {
    private data class Entry(val name: String, val uri: Uri, val size: Long, val modified: Long)

    private val work = Executors.newSingleThreadExecutor()
    private val prefs by lazy { getSharedPreferences("local-folder", MODE_PRIVATE) }
    private lateinit var status: TextView
    private lateinit var select: Button
    private lateinit var list: LinearLayout
    private var busy = false
    private val openFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                prefs.edit().putString("uri", uri.toString()).apply()
                readFolder(uri)
            } catch (_: SecurityException) {
                status.text = "无法读取该目录，请重新选择手机上的本地文件夹。"
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val main = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val margin = (20 * resources.displayMetrics.density).toInt()
            setPadding(margin, margin, margin, margin)
        }
        select = Button(this).apply {
            text = "选择人物包目录"
            setOnClickListener { openFolder.launch(prefs.getString("uri", null)?.let(Uri::parse)) }
        }
        status = TextView(this).apply {
            text = "选择包含 gj_dh_res.zip 和人物 ZIP 的文件夹。"
        }
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        main.addView(select)
        main.addView(status)
        main.addView(list)
        setContentView(ScrollView(this).apply { addView(main) })
        prefs.getString("uri", null)?.let { readFolder(Uri.parse(it)) }
    }

    private fun readFolder(tree: Uri) {
        if (busy) return
        list.removeAllViews()
        startWork("正在读取目录…") {
            val entries = listEntries(tree)
            showOnUi {
                val base = entries.firstOrNull { it.name == "gj_dh_res.zip" }
                val models = entries.filter {
                    it.name != "gj_dh_res.zip" && MODEL_ZIP.matches(it.name)
                }.sortedBy { it.name.lowercase() }
                val audio = entries.firstOrNull { it.name == "1.wav" }
                status.text = when {
                    base == null -> "此目录缺少 gj_dh_res.zip。请把它和人物 ZIP 放在同一个文件夹。"
                    models.isEmpty() -> "此目录没有人物 ZIP。"
                    else -> "找到 ${models.size} 个人物。点名字加载；返回即可切换。"
                }
                if (base != null) models.forEach { model ->
                    list.addView(Button(this).apply {
                        text = if (model.name == "MuseumGuidePilotV2.zip") {
                            "博物馆讲解员 V2"
                        } else model.name.removeSuffix(".zip")
                        isAllCaps = false
                        setOnClickListener { openModel(base, model, audio) }
                    })
                }
            }
        }
    }

    private fun listEntries(tree: Uri): List<Entry> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(
            tree, DocumentsContract.getTreeDocumentId(tree)
        )
        val fields = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)
        val entries = mutableListOf<Entry>()
        checkNotNull(contentResolver.query(children, fields, null, null, null)) { "无法读取目录。" }.use { cursor ->
            while (cursor.moveToNext()) {
                if (cursor.getString(2) != Document.MIME_TYPE_DIR) {
                    entries.add(Entry(cursor.getString(1), DocumentsContract.buildDocumentUriUsingTree(
                        tree, cursor.getString(0)
                    ), if (cursor.isNull(3)) -1 else cursor.getLong(3),
                        if (cursor.isNull(4)) -1 else cursor.getLong(4)))
                }
            }
        }
        return entries
    }

    private fun openModel(base: Entry, model: Entry, audio: Entry?) {
        if (busy) return
        startWork("正在导入 ${model.name}，首次加载请稍等…") {
            val root = File(checkNotNull(getExternalFilesDir("duix")), "model")
            val modelName = model.name.removeSuffix(".zip")
            val version = MessageDigest.getInstance("SHA-256")
                .digest("${model.uri}|${model.size}|${model.modified}".toByteArray())
                .take(8).joinToString("") { "%02x".format(it.toInt() and 0xff) }
            val localName = "${modelName}_$version"
            install(base, root, "gj_dh_res", "gj_dh_res", true)
            install(model, root, modelName, localName, false)
            val wav = File(checkNotNull(externalCacheDir), "1.wav")
            if (audio == null) {
                if (wav.exists()) check(wav.delete()) { "无法清除上一目录的测试音频。" }
            } else {
                val temp = File.createTempFile("local-wav-", ".part", wav.parentFile)
                try {
                    input(audio).use { source ->
                        temp.outputStream().buffered().use { target -> copyLimited(source, target, 16L * 1024 * 1024) }
                    }
                    check(temp.length() >= 44) { "测试音频 1.wav 不完整。" }
                    check(temp.renameTo(wav)) { "无法保存测试音频。" }
                } finally { temp.delete() }
            }
            showOnUi {
                status.text = "当前：$modelName"
                startActivity(Intent(this, CallActivity::class.java).putExtra("modelUrl", localName))
            }
        }
    }

    private fun install(entry: Entry, root: File, zipRoot: String, localName: String, base: Boolean) {
        val target = File(root, localName)
        val marker = File(root, "tmp/$localName")
        if (target.isDirectory && marker.isDirectory) return
        val staging = File(root, ".import-${UUID.randomUUID()}")
        check(staging.mkdirs()) { "无法创建导入目录。" }
        try {
            var count = 0
            var remaining = 1024L * 1024 * 1024
            ZipInputStream(input(entry).buffered()).use { zip ->
                while (true) {
                    val file = zip.nextEntry ?: break
                    if (file.name == "$zipRoot/" && file.isDirectory) continue
                    check(file.name.startsWith("$zipRoot/") && ++count <= 20000) {
                        "ZIP 结构无效，顶层目录应为 $zipRoot。"
                    }
                    val output = File(staging, file.name.substringAfter('/')).canonicalFile
                    check(output.path.startsWith(staging.canonicalPath + File.separator)) { "ZIP 路径无效。" }
                    if (file.isDirectory) {
                        check(output.isDirectory || output.mkdirs())
                    } else {
                        check(!output.exists() && (output.parentFile!!.isDirectory || output.parentFile!!.mkdirs()))
                        output.outputStream().buffered().use { remaining -= copyLimited(zip, it, remaining) }
                    }
                    zip.closeEntry()
                }
            }
            val required = if (base) {
                listOf("wenet.o" to "wo", "alpha_model.b" to "ab", "alpha_model.p" to "ap",
                    "cacert.p" to "cp", "weight_168u.b" to "wb")
            } else {
                listOf("dh_model.b" to "db", "dh_model.p" to "dp", "bbox.j" to "bj", "config.j" to "cj")
            }
            check(required.all { (source, decoded) ->
                File(staging, source).length() > 0 || File(staging, decoded).length() > 0
            } && (base || File(staging, "raw_jpgs").list()?.isNotEmpty() == true)) { "ZIP 缺少模型所需文件。" }
            check(!target.exists() || target.deleteRecursively()) { "无法替换未完成的导入。" }
            check(staging.renameTo(target) && (marker.isDirectory || marker.mkdirs())) { "无法完成导入。" }
        } finally { staging.deleteRecursively() }
    }

    private fun input(entry: Entry): InputStream =
        checkNotNull(contentResolver.openInputStream(entry.uri)) { "无法打开 ${entry.name}。" }

    private fun copyLimited(source: InputStream, output: java.io.OutputStream, limit: Long): Long {
        var bytes = 0L
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = source.read(buffer)
            if (n < 0) return bytes
            bytes += n
            check(bytes <= limit) { "文件解压后过大。" }
            output.write(buffer, 0, n)
        }
    }

    private fun startWork(message: String, task: () -> Unit) {
        setBusy(true)
        status.text = message
        work.execute {
            try { task() } catch (error: Exception) {
                showOnUi { status.text = "读取失败：${error.localizedMessage ?: "请检查文件后重试。"}" }
            } finally { showOnUi { setBusy(false) } }
        }
    }

    private fun setBusy(value: Boolean) {
        busy = value
        select.isEnabled = !value
        for (i in 0 until list.childCount) list.getChildAt(i).isEnabled = !value
    }

    private fun showOnUi(callback: () -> Unit) =
        runOnUiThread { if (!isDestroyed && !isFinishing) callback() }

    override fun onDestroy() {
        work.shutdown()
        super.onDestroy()
    }

    companion object {
        private val MODEL_ZIP = Regex("[\\p{L}\\p{N}_-]+\\.zip")
    }
}
