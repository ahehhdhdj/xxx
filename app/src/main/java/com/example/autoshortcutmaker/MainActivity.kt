package com.example.autoshortcutmaker

import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

private class MatchCandidate(
    val app: MainActivity.InstalledApp,
    var icon: MainActivity.GalleryIcon?,
    var score: Double,
    var reason: String
)

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView

    data class InstalledApp(
        val packageName: String,
        val label: String,
        val defaultIconB64: String,
        val silhouette: List<Float>
    )

    data class GalleryIcon(
        val id: String,
        val uri: Uri,
        val displayName: String,
        val thumbB64: String,
        val silhouette: List<Float>
    )

    private var cachedApps: List<InstalledApp> = emptyList()
    private val loadedGalleryIcons = LinkedHashMap<String, GalleryIcon>()
    private var overrideTargetPackage: String? = null

    private val pickMultipleImagesLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK && result.data != null) {
                val uris = ArrayList<Uri>()
                val clip = result.data?.clipData
                if (clip != null) {
                    for (i in 0 until clip.itemCount) {
                        clip.getItemAt(i)?.uri?.let { uris.add(it) }
                    }
                } else {
                    result.data?.data?.let { uris.add(it) }
                }
                if (uris.isNotEmpty()) {
                    processPickedUris(uris)
                }
            }
        }

    private val pickFolderLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri ->
            if (treeUri != null) {
                val uris = collectImageUrisFromTree(treeUri)
                if (uris.isNotEmpty()) {
                    processPickedUris(uris)
                } else {
                    Toast.makeText(this, "В папке не найдено PNG/JPG/WebP", Toast.LENGTH_SHORT).show()
                }
            }
        }

    private val pickSingleOverrideLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val targetPkg = overrideTargetPackage
            overrideTargetPackage = null
            if (result.resultCode == RESULT_OK && result.data?.data != null && !targetPkg.isNullOrBlank()) {
                val uri = result.data!!.data!!
                Thread {
                    val gIcon = decodeGalleryIcon(uri)
                    if (gIcon != null) {
                        loadedGalleryIcons[gIcon.id] = gIcon
                        val payload = JSONObject().apply {
                            put("packageName", targetPkg)
                            put("iconId", gIcon.id)
                            put("iconName", gIcon.displayName)
                            put("thumbB64", gIcon.thumbB64)
                        }
                        runOnUiThread {
                            webView.evaluateJavascript(
                                "window.onManualIconPicked(${JSONObject.quote(payload.toString())});",
                                null
                            )
                        }
                    }
                }.start()
            }
        }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        webView = findViewById(R.id.webView)
        val settings: WebSettings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.allowFileAccess = true
        settings.allowContentAccess = true

        webView.webViewClient = WebViewClient()
        webView.webChromeClient = WebChromeClient()
        webView.addJavascriptInterface(ShortcutBridge(), "AndroidBridge")
        webView.loadUrl("file:///android_asset/index.html")
    }

    private fun collectImageUrisFromTree(treeUri: Uri): List<Uri> {
        val out = ArrayList<Uri>()
        try {
            val docId = DocumentsContract.getTreeDocumentId(treeUri)
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
            contentResolver.query(
                childrenUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE
                ),
                null,
                null,
                null
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                while (cursor.moveToNext() && out.size < 400) {
                    val childId = if (idIdx >= 0) cursor.getString(idIdx) else continue
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx) ?: "" else ""
                    val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx) ?: "" else ""
                    val lower = name.lowercase()
                    if (mime.startsWith("image/") ||
                        lower.endsWith(".png") ||
                        lower.endsWith(".jpg") ||
                        lower.endsWith(".jpeg") ||
                        lower.endsWith(".webp")
                    ) {
                        out.add(DocumentsContract.buildDocumentUriUsingTree(treeUri, childId))
                    }
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    private fun processPickedUris(uris: List<Uri>) {
        runOnUiThread {
            webView.evaluateJavascript("window.onNativeLoading('Обработка ${uris.size} иконок...');", null)
        }
        Thread {
            if (cachedApps.isEmpty()) {
                cachedApps = loadInstalledApps()
            }
            val newlyAdded = ArrayList<GalleryIcon>()
            for (uri in uris.take(400)) {
                val gi = decodeGalleryIcon(uri)
                if (gi != null) {
                    loadedGalleryIcons[gi.id] = gi
                    newlyAdded.add(gi)
                }
            }
            val matchesJson = buildAutoMatchesJson()
            val galleryJson = JSONArray().apply {
                for (g in loadedGalleryIcons.values) {
                    put(JSONObject().apply {
                        put("id", g.id)
                        put("name", g.displayName)
                        put("thumbB64", g.thumbB64)
                    })
                }
            }.toString()

            runOnUiThread {
                webView.evaluateJavascript(
                    "window.onGalleryIconsMatched(${JSONObject.quote(matchesJson)}, ${JSONObject.quote(galleryJson)}, ${newlyAdded.size});",
                    null
                )
            }
        }.start()
    }

    private fun loadInstalledApps(): List<InstalledApp> {
        val pm = packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val resolveInfos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(mainIntent, PackageManager.ResolveInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(mainIntent, 0)
        }

        val map = LinkedHashMap<String, InstalledApp>()
        for (ri in resolveInfos) {
            val pkg = ri.activityInfo?.packageName ?: continue
            if (pkg == packageName || map.containsKey(pkg)) continue
            val label = ri.loadLabel(pm)?.toString()?.trim().takeUnless { it.isNullOrEmpty() } ?: pkg
            val drawable = try {
                ri.loadIcon(pm)
            } catch (_: Exception) {
                null
            }
            val bmp = drawableToBitmap(drawable, 96)
            val b64 = bitmapToPngBase64(bmp)
            val sil = computeSilhouette(bmp)
            bmp.recycle()
            map[pkg] = InstalledApp(pkg, label, b64, sil)
        }
        return map.values.sortedBy { it.label.lowercase() }
    }

    private fun decodeGalleryIcon(uri: Uri): GalleryIcon? {
        return try {
            val name = queryDisplayName(uri)
            val optsBounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, optsBounds)
            }
            val maxDim = max(optsBounds.outWidth, optsBounds.outHeight)
            val sample = if (maxDim > 256) max(1, maxDim / 192) else 1
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val raw = contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, opts)
            } ?: return null

            val scaled = Bitmap.createScaledBitmap(raw, 128, 128, true)
            if (scaled != raw) raw.recycle()
            val b64 = bitmapToPngBase64(scaled)
            val sil = computeSilhouette(scaled)
            scaled.recycle()

            val id = java.lang.Long.toHexString(uri.toString().hashCode().toLong() and 0xFFFFFFFFL) + "_" + java.lang.Long.toHexString(name.hashCode().toLong() and 0xFFFFFFFFL)
            GalleryIcon(id, uri, name, b64, sil)
        } catch (_: Exception) {
            null
        }
    }

    private fun queryDisplayName(uri: Uri): String {
        var name: String? = null
        try {
            val cursor: Cursor? = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            cursor?.use {
                if (it.moveToFirst()) {
                    val idx = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) name = it.getString(idx)
                }
            }
        } catch (_: Exception) {
        }
        return name ?: uri.lastPathSegment?.substringAfterLast('/') ?: "icon.png"
    }

    private fun drawableToBitmap(drawable: Drawable?, size: Int): Bitmap {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        if (drawable == null) return bmp
        val canvas = Canvas(bmp)
        drawable.setBounds(0, 0, size, size)
        drawable.draw(canvas)
        return bmp
    }

    private fun bitmapToPngBase64(bmp: Bitmap): String {
        val baos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 95, baos)
        return "data:image/png;base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
    }

    private fun computeSilhouette(bmp: Bitmap): List<Float> {
        val small = Bitmap.createScaledBitmap(bmp, 16, 16, true)
        val out = ArrayList<Float>(256)
        var hasAlphaDiff = false
        var minA = 255
        var maxA = 0
        for (y in 0 until 16) {
            for (x in 0 until 16) {
                val p = small.getPixel(x, y)
                val a = (p ushr 24) and 0xFF
                minA = min(minA, a)
                maxA = max(maxA, a)
            }
        }
        hasAlphaDiff = (maxA - minA) > 40
        for (y in 0 until 16) {
            for (x in 0 until 16) {
                val p = small.getPixel(x, y)
                val a = ((p ushr 24) and 0xFF) / 255f
                val r = ((p ushr 16) and 0xFF) / 255f
                val g = ((p ushr 8) and 0xFF) / 255f
                val b = (p and 0xFF) / 255f
                val lum = 0.299f * r + 0.587f * g + 0.114f * b
                out.add(if (hasAlphaDiff) a else lum)
            }
        }
        if (small != bmp) small.recycle()
        return out
    }

    private fun normToken(s: String): String {
        return s.substringBeforeLast('.')
            .lowercase()
            .replace(Regex("[^a-zа-яё0-9]+"), "")
    }

    private fun buildAutoMatchesJson(): String {
        val icons = loadedGalleryIcons.values.toList()
        val arr = JSONArray()
        val usedIconIds = HashSet<String>()



        val candidates = cachedApps.map { app ->
            val pkgNorm = normToken(app.packageName)
            val pkgParts = app.packageName.lowercase().split('.').filter {
                it.length >= 3 && it !in setOf("com", "org", "net", "app", "android", "google", "client", "messenger", "hihonor", "honor", "huawei")
            }
            val labelNorm = normToken(app.label)

            var bestIcon: GalleryIcon? = null
            var bestScore = 0.0
            var bestReason = ""

            for (gi in icons) {
                val fileBase = gi.displayName.substringBeforeLast('.').lowercase()
                val fileNorm = normToken(gi.displayName)
                var score = 0.0
                var reason = ""

                if (fileBase == app.packageName.lowercase() || fileNorm == pkgNorm) {
                    score = 100.0
                    reason = "Точное имя пакета"
                } else if (labelNorm.length >= 3 && (fileNorm == labelNorm || fileNorm.contains(labelNorm))) {
                    score = 88.0
                    reason = "По названию приложения"
                } else if (pkgParts.any { part -> fileNorm.contains(part) }) {
                    score = 76.0
                    reason = "По части пакета"
                }

                if (score > bestScore) {
                    bestScore = score
                    bestIcon = gi
                    bestReason = reason
                }
            }
            MatchCandidate(app, if (bestScore >= 70.0) bestIcon else null, bestScore, bestReason)
        }

        for (c in candidates.filter { it.icon != null }.sortedByDescending { it.score }) {
            val gi = c.icon ?: continue
            if (!usedIconIds.contains(gi.id)) {
                usedIconIds.add(gi.id)
            } else {
                c.icon = null
                c.score = 0.0
                c.reason = ""
            }
        }

        for (c in candidates.filter { it.icon == null }) {
            var bestIcon: GalleryIcon? = null
            var bestSim = 0.0
            for (gi in icons) {
                if (usedIconIds.contains(gi.id)) continue
                var diff = 0f
                for (i in 0 until 256) {
                    diff += abs(c.app.silhouette[i] - gi.silhouette[i])
                }
                val sim = max(0.0, 1.0 - (diff / 256.0))
                if (sim > bestSim) {
                    bestSim = sim
                    bestIcon = gi
                }
            }
            if (bestIcon != null && bestSim >= 0.88) {
                usedIconIds.add(bestIcon.id)
                c.icon = bestIcon
                c.score = bestSim * 60.0
                c.reason = "По силуэту (${(bestSim * 100).toInt()}%)"
            }
        }

        for (c in candidates) {
            arr.put(JSONObject().apply {
                put("packageName", c.app.packageName)
                put("label", c.app.label)
                put("defaultIconB64", c.app.defaultIconB64)
                val gi = c.icon
                if (gi != null) {
                    put("matchedIconId", gi.id)
                    put("matchedIconName", gi.displayName)
                    put("matchedThumbB64", gi.thumbB64)
                    put("matchScore", c.score)
                    put("matchReason", c.reason)
                }
            })
        }
        return arr.toString()
    }

    private fun loadFullBitmapForShortcut(uri: Uri): Bitmap? {
        return try {
            contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it)
            }
        } catch (_: Exception) {
            null
        }
    }

    inner class ShortcutBridge {
        @JavascriptInterface
        fun scanApps() {
            Thread {
                cachedApps = loadInstalledApps()
                val json = buildAutoMatchesJson()
                runOnUiThread {
                    webView.evaluateJavascript("window.onAppsLoaded(${JSONObject.quote(json)});", null)
                }
            }.start()
        }

        @JavascriptInterface
        fun pickGalleryImages() {
            runOnUiThread {
                val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    type = "image/*"
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    addCategory(Intent.CATEGORY_OPENABLE)
                }
                pickMultipleImagesLauncher.launch(Intent.createChooser(intent, "Выбери перекрашенные иконки"))
            }
        }

        @JavascriptInterface
        fun pickIconsFolder() {
            runOnUiThread {
                pickFolderLauncher.launch(null)
            }
        }

        @JavascriptInterface
        fun pickSingleIconForApp(packageName: String) {
            overrideTargetPackage = packageName
            runOnUiThread {
                val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    type = "image/*"
                    addCategory(Intent.CATEGORY_OPENABLE)
                }
                pickSingleOverrideLauncher.launch(Intent.createChooser(intent, "Выбери иконку из галереи"))
            }
        }

        @JavascriptInterface
        fun pinAppShortcut(packageName: String, customLabel: String, iconId: String): Boolean {
            val gIcon = loadedGalleryIcons[iconId] ?: return false
            val bmp = loadFullBitmapForShortcut(gIcon.uri) ?: return false

            if (!ShortcutManagerCompat.isRequestPinShortcutSupported(this@MainActivity)) {
                runOnUiThread {
                    Toast.makeText(this@MainActivity, "Лаунчер не поддерживает закрепление ярлыков", Toast.LENGTH_LONG).show()
                }
                bmp.recycle()
                return false
            }

            val launchIntent = Intent(this@MainActivity, LaunchProxyActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                data = Uri.parse("autoshortcut://launch?pkg=$packageName")
                putExtra("target_package", packageName)
            }

            val shortcutId = "asm_${packageName}_${System.currentTimeMillis()}"
            val shortcut = ShortcutInfoCompat.Builder(this@MainActivity, shortcutId)
                .setShortLabel(customLabel.ifBlank { packageName })
                .setLongLabel(customLabel.ifBlank { packageName })
                .setIcon(IconCompat.createWithBitmap(bmp))
                .setIntent(launchIntent)
                .build()

            val ok = ShortcutManagerCompat.requestPinShortcut(this@MainActivity, shortcut, null)
            bmp.recycle()
            return ok
        }
    }
}
