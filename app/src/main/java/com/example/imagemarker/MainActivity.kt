package com.example.imagemarker

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.json.JSONArray
import java.io.IOException

class MainActivity : AppCompatActivity() {

    private lateinit var drawingView: DrawingImageView
    private lateinit var tvHint: TextView
    private lateinit var layoutSaveButtons: LinearLayout
    private lateinit var btnOpen: Button
    private lateinit var btnLine: Button
    private lateinit var btnUndo: Button
    private lateinit var btnClear: Button
    private lateinit var btnSave: Button
    private lateinit var btnSavePath: Button

    private val prefs by lazy { getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }

    private var originalImageUri: Uri? = null
    // Android 11+ 的系统删除对话框会触发 onResume，用此标志跳过那次自动加载
    private var skipNextAutoLoad = false

    private val pickImageLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            result.data?.data?.let { uri ->
                loadImage(uri)
            }
        }
    }

    // 选择保存文件夹（系统文件夹选择界面）
    private val pickFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
                val added = addSavePath(uri)
                showToast(if (added) R.string.save_path_added else R.string.save_path_exists)
            } catch (e: SecurityException) {
                e.printStackTrace()
                showToast(R.string.save_path_invalid)
            }
        }
    }

    private val deleteLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            showToast(R.string.delete_success)
        }
    }

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) {
            loadLatestImage()
        } else {
            showToast(R.string.permission_denied)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        initViews()
        updateModeButton()
        setupListeners()
        rebuildSaveButtons()
    }

    override fun onResume() {
        super.onResume()
        // 授权可能在应用外被撤销，回到前台时同步一次底部保存按钮
        rebuildSaveButtons()
        if (skipNextAutoLoad) {
            skipNextAutoLoad = false
            return
        }
        // 没有图片时（初次打开 / 保存后 / 切换回来），自动加载最近的一张
        if (!drawingView.hasImage()) {
            checkPermissionAndLoadImage()
        }
    }

    private fun initViews() {
        drawingView = findViewById(R.id.drawingView)
        tvHint = findViewById(R.id.tvHint)
        layoutSaveButtons = findViewById(R.id.layoutSaveButtons)
        btnOpen = findViewById(R.id.btnOpen)
        btnLine = findViewById(R.id.btnLine)
        btnUndo = findViewById(R.id.btnUndo)
        btnClear = findViewById(R.id.btnClear)
        btnSave = findViewById(R.id.btnSave)
        btnSavePath = findViewById(R.id.btnSavePath)
    }

    // 按钮文字显示当前所处的划线模式
    private fun updateModeButton() {
        btnLine.setText(
            when (drawingView.getDrawMode()) {
                DrawingImageView.DrawMode.LINE -> R.string.two_point_line
                DrawingImageView.DrawMode.FREE -> R.string.free_draw
            }
        )
    }

    private fun setupListeners() {
        btnOpen.setOnClickListener {
            checkPermissionAndLoadImage()
        }

        btnLine.setOnClickListener {
            if (!drawingView.hasImage()) {
                showToast(R.string.no_image_loaded)
                return@setOnClickListener
            }
            // 点击按钮直接在两种模式之间切换
            val toLine = drawingView.getDrawMode() != DrawingImageView.DrawMode.LINE
            drawingView.setDrawMode(
                if (toLine) DrawingImageView.DrawMode.LINE
                else DrawingImageView.DrawMode.FREE
            )
            updateModeButton()
            showToast(if (toLine) R.string.line_mode_on else R.string.line_mode_off)
        }

        btnUndo.setOnClickListener {
            if (!drawingView.hasImage()) {
                showToast(R.string.no_image_loaded)
                return@setOnClickListener
            }
            if (drawingView.undo()) {
                showToast(R.string.undo_done)
            } else {
                showToast(R.string.nothing_to_undo)
            }
        }

        btnClear.setOnClickListener {
            if (!drawingView.hasImage()) {
                showToast(R.string.no_image_loaded)
                return@setOnClickListener
            }
            drawingView.clearAll()
            showToast(R.string.cleared)
        }

        // 工具栏的“保存”按钮保存到默认位置（原图所在目录/相册）
        btnSave.setOnClickListener {
            saveImage(null)
        }

        btnSavePath.setOnClickListener {
            showSavePathDialog()
        }
    }

    // ---------------- 保存路径设置 ----------------

    private fun showSavePathDialog() {
        // 使用自定义布局，保证保存路径列表在任何情况下都可见、可滚动
        val content = layoutInflater.inflate(R.layout.dialog_save_path, null)
        val tvSummary = content.findViewById<TextView>(R.id.tvSavePathSummary)
        val tvSavedTitle = content.findViewById<TextView>(R.id.tvSavedPathsTitle)
        val tvNoSaved = content.findViewById<TextView>(R.id.tvNoSavedPaths)
        val layoutSaved = content.findViewById<LinearLayout>(R.id.layoutSavePaths)
        val tvRecentTitle = content.findViewById<TextView>(R.id.tvRecentTitle)
        val layoutRecent = content.findViewById<LinearLayout>(R.id.layoutRecentFolders)
        val tvNoRecent = content.findViewById<TextView>(R.id.tvNoRecent)

        // 在对话框内增删路径后立即刷新列表，不必关闭再打开
        fun refreshLists() {
            val paths = getValidSavePaths()
            tvSummary.text = getString(R.string.save_path_summary, paths.size)

            layoutSaved.removeAllViews()
            tvSavedTitle.visibility = if (paths.isEmpty()) View.GONE else View.VISIBLE
            tvNoSaved.visibility = if (paths.isEmpty()) View.VISIBLE else View.GONE

            paths.forEach { uri ->
                val item = layoutInflater.inflate(R.layout.item_save_folder, layoutSaved, false)
                item.findViewById<TextView>(R.id.tvFolderName).text = describeTreeUri(uri)
                item.findViewById<Button>(R.id.btnRemoveFolder).apply {
                    visibility = View.VISIBLE
                    setOnClickListener {
                        removeSavePath(uri)
                        showToast(R.string.save_path_removed)
                        refreshLists()
                    }
                }
                layoutSaved.addView(item)
            }

            // 授权仍然有效、但还没有加入保存列表的文件夹，可点击直接添加
            val recents = getAddableRecentFolders(paths)
            layoutRecent.removeAllViews()
            tvRecentTitle.visibility = if (recents.isEmpty()) View.GONE else View.VISIBLE
            layoutRecent.visibility = if (recents.isEmpty()) View.GONE else View.VISIBLE
            tvNoRecent.visibility = if (recents.isEmpty()) View.VISIBLE else View.GONE

            recents.forEach { uri ->
                val item = layoutInflater.inflate(R.layout.item_save_folder, layoutRecent, false)
                item.findViewById<TextView>(R.id.tvFolderName).text = describeTreeUri(uri)
                item.findViewById<Button>(R.id.btnRemoveFolder).visibility = View.GONE
                item.setOnClickListener {
                    val added = addSavePath(uri)
                    showToast(if (added) R.string.save_path_added else R.string.save_path_exists)
                    refreshLists()
                }
                layoutRecent.addView(item)
            }
        }

        refreshLists()

        AlertDialog.Builder(this)
            .setTitle(R.string.save_path_title)
            .setView(content)
            .setPositiveButton(R.string.save_path_add) { _, _ ->
                pickFolderLauncher.launch(getValidSavePaths().lastOrNull())
            }
            .setNeutralButton(R.string.save_path_clear_all) { _, _ ->
                clearSavePaths()
                showToast(R.string.save_path_cleared)
            }
            .setNegativeButton(R.string.save_path_close, null)
            .create()
            .show()
    }

    // 读取已保存的路径列表（兼容旧版本只保存了一个路径的情况）
    private fun getSavePaths(): List<Uri> {
        val json = prefs.getString(KEY_SAVE_PATHS, null)
        if (json == null) {
            // 旧版本迁移：把原来的单个保存路径转成列表
            val legacy = prefs.getString(KEY_SAVE_PATH, null)?.let { Uri.parse(it) }
            val migrated = listOfNotNull(legacy)
            persistSavePaths(migrated)
            return migrated
        }
        return try {
            val array = JSONArray(json)
            (0 until array.length()).map { Uri.parse(array.getString(it)) }
        } catch (e: Exception) {
            emptyList()
        }
    }

    // 只返回授权仍然有效的路径，并顺带清理已失效的记录
    private fun getValidSavePaths(): List<Uri> {
        val stored = getSavePaths()
        val valid = stored.filter { hasWritePermission(it) }
        if (valid.size != stored.size) {
            persistSavePaths(valid)
        }
        return valid
    }

    private fun persistSavePaths(uris: List<Uri>) {
        val array = JSONArray()
        uris.forEach { array.put(it.toString()) }
        prefs.edit().putString(KEY_SAVE_PATHS, array.toString()).apply()
    }

    // 添加一个保存路径，已存在时返回 false
    private fun addSavePath(uri: Uri): Boolean {
        val list = getSavePaths().toMutableList()
        if (list.any { it == uri }) {
            return false
        }
        list.add(uri)
        persistSavePaths(list)
        rebuildSaveButtons()
        return true
    }

    // 移除一个保存路径，并释放对应的持久化授权
    private fun removeSavePath(uri: Uri) {
        persistSavePaths(getSavePaths().filter { it != uri })
        try {
            contentResolver.releasePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (e: SecurityException) {
            e.printStackTrace()
        }
        rebuildSaveButtons()
    }

    private fun clearSavePaths() {
        getSavePaths().forEach { uri ->
            try {
                contentResolver.releasePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (e: SecurityException) {
                e.printStackTrace()
            }
        }
        prefs.edit().remove(KEY_SAVE_PATHS).remove(KEY_SAVE_PATH).apply()
        rebuildSaveButtons()
    }

    // 授权仍然有效、但还没有加入保存列表的文件夹（供快速添加）
    private fun getAddableRecentFolders(excluded: List<Uri>): List<Uri> =
        contentResolver.persistedUriPermissions
            .filter { it.isWritePermission }
            .map { it.uri }
            .distinct()
            .filter { uri -> excluded.none { it == uri } }
            .take(MAX_RECENT_FOLDERS)

    // 底部按钮栏：每个保存路径对应一个保存按钮
    private fun rebuildSaveButtons() {
        layoutSaveButtons.removeAllViews()

        val paths = getValidSavePaths()
        if (paths.isEmpty()) {
            val hint = TextView(this).apply {
                text = getString(R.string.save_buttons_empty)
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.white))
                textSize = 12f
                alpha = 0.85f
                setPadding(dpToPx(8), dpToPx(8), dpToPx(8), dpToPx(8))
            }
            layoutSaveButtons.addView(hint)
            return
        }

        val labels = buildSaveButtonLabels(paths)
        paths.forEachIndexed { index, uri ->
            val button = layoutInflater.inflate(
                R.layout.item_save_button, layoutSaveButtons, false
            ) as Button
            button.text = getString(R.string.save_to_folder, labels[index])
            button.setOnClickListener { saveImage(uri) }
            val params = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dpToPx(4) }
            layoutSaveButtons.addView(button, params)
        }
    }

    // 按钮文字优先使用文件夹名；重名时退回完整路径
    private fun buildSaveButtonLabels(uris: List<Uri>): List<String> {
        val shortNames = uris.map { uri ->
            val description = describeTreeUri(uri)
            val index = description.lastIndexOf('/')
            if (index >= 0 && index < description.length - 1) {
                description.substring(index + 1)
            } else {
                description
            }
        }
        return uris.mapIndexed { index, uri ->
            if (shortNames.count { it == shortNames[index] } > 1) {
                describeTreeUri(uri)
            } else {
                shortNames[index]
            }
        }
    }

    private fun dpToPx(dp: Int): Int = (dp * resources.displayMetrics.density).toInt()

    private fun hasWritePermission(uri: Uri): Boolean =
        contentResolver.persistedUriPermissions.any {
            it.uri == uri && it.isWritePermission
        }

    // 把 tree Uri 转换成便于阅读的路径文字
    private fun describeTreeUri(uri: Uri): String {
        val docId = try {
            DocumentsContract.getTreeDocumentId(uri)
        } catch (e: Exception) {
            null
        } ?: return uri.toString()
        val parts = docId.split(":")
        val root = if (parts[0] == "primary") "内部存储" else parts[0]
        val path = if (parts.size > 1) parts[1] else ""
        return if (path.isEmpty()) root else root + "/" + path
    }

    private fun checkPermissionAndLoadImage() {
        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_IMAGES
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }

        when {
            ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED -> {
                loadLatestImage()
            }
            else -> {
                requestPermissionLauncher.launch(permission)
            }
        }
    }

    private fun loadLatestImage() {
        val projection = arrayOf(MediaStore.Images.Media._ID)
        val sortOrder = "${MediaStore.Images.Media.DATE_ADDED} DESC"

        contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            projection,
            null,
            null,
            sortOrder
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idColumn = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val id = cursor.getLong(idColumn)
                val uri = Uri.withAppendedPath(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    id.toString()
                )
                loadImage(uri)
            } else {
                showToast(R.string.no_image_found)
            }
        } ?: showToast(R.string.no_image_found)
    }

    private fun loadImage(uri: Uri) {
        try {
            contentResolver.openInputStream(uri)?.use { inputStream ->
                val options = BitmapFactory.Options().apply {
                    inJustDecodeBounds = false
                }
                val bitmap = BitmapFactory.decodeStream(inputStream, null, options)
                bitmap?.let {
                    drawingView.setImage(it)
                    originalImageUri = uri
                    tvHint.visibility = View.GONE
                }
            }
        } catch (e: IOException) {
            e.printStackTrace()
            showToast(R.string.save_failed)
        }
    }

    // folderUri 为 null 时保存到默认位置（相册/原图所在目录）
    private fun saveImage(folderUri: Uri?) {
        if (!drawingView.hasImage()) {
            showToast(R.string.no_image_loaded)
            return
        }

        if (!drawingView.hasPaths()) {
            showToast(R.string.no_annotations)
            return
        }

        // 目标文件夹的授权可能在应用外被撤销
        if (folderUri != null && !hasWritePermission(folderUri)) {
            showToast(R.string.save_path_invalid)
            rebuildSaveButtons()
            return
        }

        // 将当前标注烘焙到图片中
        if (!drawingView.bakeAnnotationsToImage()) {
            showToast(R.string.save_failed)
            return
        }

        // 保存当前图片到相册
        val bitmap = drawingView.getCurrentBitmap()
        if (bitmap == null) {
            showToast(R.string.save_failed)
            return
        }

        // 保存新图片，获取新图片的 URI
        val filename = "IMG_ANNOTATED_${System.currentTimeMillis()}.png"
        val newUri = if (folderUri != null) {
            saveBitmapToFolder(folderUri, bitmap, filename)
        } else {
            saveBitmapToGallery(bitmap, filename)
        }
        if (newUri != null) {
            showToast(R.string.save_success)
            // 请求删除原图片
            val oldUri = originalImageUri
            // 清除主界面图片，显示提示文字
            drawingView.clearImage()
            originalImageUri = null
            tvHint.visibility = View.VISIBLE
            // 删除旧图片
            oldUri?.let { requestDeleteOriginal(it) }
        } else {
            showToast(R.string.save_failed)
        }
    }

    private fun requestDeleteOriginal(uri: Uri) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Android 11+ 使用系统删除对话框
            try {
                val deleteRequest = MediaStore.createDeleteRequest(
                    contentResolver,
                    listOf(uri)
                )
                val intentSenderRequest = IntentSenderRequest.Builder(deleteRequest.intentSender).build()
                skipNextAutoLoad = true
                deleteLauncher.launch(intentSenderRequest)
            } catch (e: Exception) {
                e.printStackTrace()
                Toast.makeText(this, "删除失败: ${e.message}", Toast.LENGTH_LONG).show()
            }
        } else {
            // Android 10 及以下直接删除
            try {
                contentResolver.delete(uri, null, null)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    private fun getOriginalImageRelativePath(): String? {
        val uri = originalImageUri ?: return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val projection = arrayOf(MediaStore.Images.Media.RELATIVE_PATH)
            contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val pathIndex = cursor.getColumnIndex(MediaStore.Images.Media.RELATIVE_PATH)
                    if (pathIndex >= 0) {
                        return cursor.getString(pathIndex)
                    }
                }
            }
        }
        return null
    }

    // 保存到用户指定的文件夹
    private fun saveBitmapToFolder(treeUri: Uri, bitmap: Bitmap, filename: String): Uri? {
        return try {
            val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(
                treeUri,
                DocumentsContract.getTreeDocumentId(treeUri)
            )
            val newFileUri = DocumentsContract.createDocument(
                contentResolver,
                parentDocUri,
                "image/png",
                filename
            ) ?: return null

            val written = contentResolver.openOutputStream(newFileUri)?.use { outputStream ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, outputStream)
            } ?: false

            if (written) {
                newFileUri
            } else {
                try {
                    DocumentsContract.deleteDocument(contentResolver, newFileUri)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
                null
            }
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    private fun saveBitmapToGallery(bitmap: Bitmap, filename: String): Uri? {
        // 获取原图片的目录路径，如果获取不到则使用默认的 Pictures 目录
        val relativePath = getOriginalImageRelativePath() ?: Environment.DIRECTORY_PICTURES

        val contentValues = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, filename)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, relativePath)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }

        val resolver = contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, contentValues)

        return try {
            uri?.let {
                resolver.openOutputStream(it)?.use { outputStream ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, outputStream)
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    contentValues.clear()
                    contentValues.put(MediaStore.Images.Media.IS_PENDING, 0)
                    resolver.update(it, contentValues, null, null)
                }
                it
            }
        } catch (e: IOException) {
            e.printStackTrace()
            uri?.let { resolver.delete(it, null, null) }
            null
        }
    }

    private fun showToast(resId: Int) {
        Toast.makeText(this, resId, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val PREFS_NAME = "image_marker_prefs"
        // 旧版本保存单个路径用的 key，仅用于升级迁移
        private const val KEY_SAVE_PATH = "save_path_uri"
        private const val KEY_SAVE_PATHS = "save_paths"
        private const val MAX_RECENT_FOLDERS = 5
    }
}
