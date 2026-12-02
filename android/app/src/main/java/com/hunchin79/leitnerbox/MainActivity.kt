package com.hunchin79.leitnerbox

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private val appUrl = "https://hunchin79.github.io/box/"

    private lateinit var webView: WebView
    private lateinit var loadingProgress: ProgressBar
    private lateinit var errorLayout: LinearLayout
    private lateinit var retryButton: MaterialButton

    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingCameraPhotoFile: File? = null
    private var pendingCameraPhotoUri: Uri? = null
    private var pendingFileChooserParams: WebChromeClient.FileChooserParams? = null
    private var pendingWebPermissionRequest: PermissionRequest? = null

    private var pendingLegacyDownload: PendingDownload? = null
    private var lastBackPressedAt = 0L

    private data class PendingDownload(
        val dataUrl: String,
        val filename: String,
        val mimeType: String
    )

    private val fileChooserLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val callback = filePathCallback
            filePathCallback = null
            if (callback == null) {
                pendingCameraPhotoUri = null
                pendingCameraPhotoFile = null
                return@registerForActivityResult
            }

            var uris: Array<Uri>? = null
            if (result.resultCode == Activity.RESULT_OK) {
                val parsed = WebChromeClient.FileChooserParams.parseResult(
                    result.resultCode,
                    result.data
                )
                if (!parsed.isNullOrEmpty()) {
                    uris = parsed
                } else {
                    val photoFile = pendingCameraPhotoFile
                    val photoUri = pendingCameraPhotoUri
                    if (photoFile != null && photoUri != null && photoFile.exists() && photoFile.length() > 0L) {
                        uris = arrayOf(photoUri)
                    }
                }
            }

            pendingCameraPhotoUri = null
            pendingCameraPhotoFile = null
            callback.onReceiveValue(uris)
        }

    private val liveCameraPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val request = pendingWebPermissionRequest
            pendingWebPermissionRequest = null
            if (request != null) {
                if (granted) {
                    request.grant(request.resources)
                } else {
                    request.deny()
                    Toast.makeText(
                        this,
                        "카메라 권한이 거부되었습니다. 기본 앨범 선택을 이용해 주세요.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

    private val fileChooserCameraPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val params = pendingFileChooserParams
            pendingFileChooserParams = null
            launchFileChooserWithParams(params, allowCamera = granted)
        }

    private val legacyStoragePermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val pending = pendingLegacyDownload
            pendingLegacyDownload = null
            if (granted && pending != null) {
                saveDataUrlToDownloads(pending.dataUrl, pending.filename, pending.mimeType)
            } else if (pending != null) {
                Toast.makeText(
                    this,
                    "저장 공간 권한이 없어 파일을 저장할 수 없습니다.",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val rootContainer = findViewById<View>(R.id.root_container)
        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        webView = findViewById(R.id.webview)
        loadingProgress = findViewById(R.id.loading_progress)
        errorLayout = findViewById(R.id.error_layout)
        retryButton = findViewById(R.id.retry_button)

        retryButton.setOnClickListener {
            errorLayout.visibility = View.GONE
            webView.visibility = View.VISIBLE
            webView.loadUrl(appUrl)
        }

        configureWebView()
        setupBackNavigation()

        if (savedInstanceState == null) {
            webView.loadUrl(appUrl)
        } else {
            webView.restoreState(savedInstanceState)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        }

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
        }

        webView.addJavascriptInterface(AndroidDownloadBridge(), "AndroidDownloadBridge")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val uri = request?.url ?: return false
                val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()
                if (scheme != "http" && scheme != "https") {
                    openExternalUri(uri)
                    return true
                }

                val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
                val keepInWebView = host == "hunchin79.github.io" ||
                    host == "accounts.google.com" ||
                    host.endsWith(".firebaseapp.com") ||
                    host.endsWith(".web.app")

                return if (keepInWebView) {
                    false
                } else {
                    openExternalUri(uri)
                    true
                }
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                errorLayout.visibility = View.GONE
                webView.visibility = View.VISIBLE
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                loadingProgress.visibility = View.GONE
                injectBlobRevokeDelayShim()
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true) {
                    loadingProgress.visibility = View.GONE
                    webView.visibility = View.GONE
                    errorLayout.visibility = View.VISIBLE
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (newProgress in 1..95) {
                    loadingProgress.visibility = View.VISIBLE
                    loadingProgress.progress = newProgress
                } else {
                    loadingProgress.visibility = View.GONE
                }
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                if (request == null) return
                runOnUiThread {
                    val needsCamera = request.resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)
                    if (!needsCamera) {
                        request.grant(request.resources)
                        return@runOnUiThread
                    }

                    val hasCamera = ContextCompat.checkSelfPermission(
                        this@MainActivity,
                        Manifest.permission.CAMERA
                    ) == PackageManager.PERMISSION_GRANTED

                    if (hasCamera) {
                        request.grant(request.resources)
                    } else {
                        pendingWebPermissionRequest?.deny()
                        pendingWebPermissionRequest = request
                        liveCameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                    }
                }
            }

            override fun onPermissionRequestCanceled(request: PermissionRequest?) {
                if (pendingWebPermissionRequest == request) {
                    pendingWebPermissionRequest = null
                }
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                this@MainActivity.filePathCallback?.onReceiveValue(null)
                this@MainActivity.filePathCallback = filePathCallback

                val acceptTypes = fileChooserParams?.acceptTypes
                    ?.joinToString(",")
                    ?.lowercase(Locale.ROOT)
                    .orEmpty()
                val isImagePicker = acceptTypes.contains("image") ||
                    fileChooserParams?.isCaptureEnabled == true

                if (isImagePicker) {
                    val hasCamera = ContextCompat.checkSelfPermission(
                        this@MainActivity,
                        Manifest.permission.CAMERA
                    ) == PackageManager.PERMISSION_GRANTED

                    if (!hasCamera && fileChooserParams?.isCaptureEnabled == true) {
                        pendingFileChooserParams = fileChooserParams
                        fileChooserCameraPermLauncher.launch(Manifest.permission.CAMERA)
                        return true
                    }

                    launchFileChooserWithParams(fileChooserParams, allowCamera = hasCamera)
                } else {
                    launchFileChooserWithParams(fileChooserParams, allowCamera = false)
                }
                return true
            }
        }

        webView.setDownloadListener { url, _, contentDisposition, mimeType, _ ->
            handleWebDownload(url, contentDisposition, mimeType)
        }
    }

    private fun injectBlobRevokeDelayShim() {
        // Delay URL.revokeObjectURL so WebView's asynchronous DownloadListener can still fetch blob: URLs
        val js = """
            (function() {
              if (window.__androidBlobPatched) return;
              window.__androidBlobPatched = true;
              var origRevoke = URL.revokeObjectURL;
              URL.revokeObjectURL = function(u) {
                setTimeout(function() {
                  try { origRevoke.call(URL, u); } catch (e) {}
                }, 10000);
              };
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
    }

    private fun launchFileChooserWithParams(
        params: WebChromeClient.FileChooserParams?,
        allowCamera: Boolean
    ) {
        val acceptTypes = params?.acceptTypes
            ?.joinToString(",")
            ?.lowercase(Locale.ROOT)
            .orEmpty()
        val isImagePicker = acceptTypes.contains("image") || params?.isCaptureEnabled == true

        try {
            if (isImagePicker) {
                val cameraIntent = if (allowCamera) createCameraCaptureIntent() else null

                if (params?.isCaptureEnabled == true && cameraIntent != null) {
                    fileChooserLauncher.launch(cameraIntent)
                    return
                }

                val galleryIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "image/*"
                }
                val chooser = Intent.createChooser(galleryIntent, "사진 선택 또는 촬영")
                if (cameraIntent != null) {
                    chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(cameraIntent))
                }
                fileChooserLauncher.launch(chooser)
            } else {
                val docIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(
                        Intent.EXTRA_MIME_TYPES,
                        arrayOf(
                            "text/csv",
                            "text/comma-separated-values",
                            "text/plain",
                            "application/csv",
                            "application/vnd.ms-excel",
                            "*/*"
                        )
                    )
                }
                fileChooserLauncher.launch(Intent.createChooser(docIntent, "CSV / 텍스트 파일 선택"))
            }
        } catch (e: Exception) {
            filePathCallback?.onReceiveValue(null)
            filePathCallback = null
            pendingCameraPhotoUri = null
            pendingCameraPhotoFile = null
            Toast.makeText(this, "파일 선택 화면을 열 수 없습니다.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun createCameraCaptureIntent(): Intent? {
        return try {
            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val photoFile = File.createTempFile("capture_${timestamp}_", ".jpg", cacheDir)
            val photoUri = FileProvider.getUriForFile(
                this,
                "${packageName}.fileprovider",
                photoFile
            )
            pendingCameraPhotoFile = photoFile
            pendingCameraPhotoUri = photoUri

            Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
                putExtra(MediaStore.EXTRA_OUTPUT, photoUri)
                addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } catch (e: Exception) {
            pendingCameraPhotoFile = null
            pendingCameraPhotoUri = null
            null
        }
    }

    private fun handleWebDownload(url: String?, contentDisposition: String?, mimeType: String?) {
        if (url.isNullOrBlank()) return
        val resolvedMime = mimeType?.takeIf { it.isNotBlank() } ?: guessMimeFromUrl(url)
        val filename = extractFileName(url, contentDisposition, resolvedMime)

        when {
            url.startsWith("data:") -> {
                saveDataUrlToDownloads(url, filename, resolvedMime)
            }

            url.startsWith("blob:") -> {
                val jsUrl = JSONObject.quote(url)
                val jsName = JSONObject.quote(filename)
                val jsMime = JSONObject.quote(resolvedMime)
                val js = """
                    (function() {
                      fetch($jsUrl)
                        .then(function(res) { return res.blob(); })
                        .then(function(blob) {
                          var reader = new FileReader();
                          reader.onloadend = function() {
                            if (typeof reader.result === 'string' && window.AndroidDownloadBridge) {
                              window.AndroidDownloadBridge.saveDownloadedFile(reader.result, $jsName, blob.type || $jsMime);
                            }
                          };
                          reader.readAsDataURL(blob);
                        })
                        .catch(function() {
                          if (window.AndroidDownloadBridge) {
                            window.AndroidDownloadBridge.notifyDownloadError();
                          }
                        });
                    })();
                """.trimIndent()
                webView.evaluateJavascript(js, null)
            }

            url.startsWith("http://") || url.startsWith("https://") -> {
                try {
                    val request = DownloadManager.Request(Uri.parse(url)).apply {
                        setMimeType(resolvedMime)
                        setTitle(filename)
                        setDescription("라이트너 암기장 파일 다운로드")
                        setNotificationVisibility(
                            DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                        )
                        setDestinationInExternalPublicDir(
                            Environment.DIRECTORY_DOWNLOADS,
                            filename
                        )
                    }
                    val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
                    dm.enqueue(request)
                    Toast.makeText(
                        this,
                        "다운로드를 시작합니다: $filename",
                        Toast.LENGTH_SHORT
                    ).show()
                } catch (e: Exception) {
                    Toast.makeText(this, "파일 다운로드에 실패했습니다.", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    inner class AndroidDownloadBridge {
        @JavascriptInterface
        fun saveDownloadedFile(dataUrl: String, filename: String, mimeType: String) {
            runOnUiThread {
                saveDataUrlToDownloads(dataUrl, filename, mimeType)
            }
        }

        @JavascriptInterface
        fun notifyDownloadError() {
            runOnUiThread {
                Toast.makeText(
                    this@MainActivity,
                    "파일 변환 중 오류가 발생했습니다. 다시 시도해 주세요.",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun saveDataUrlToDownloads(dataUrl: String, filename: String, mimeType: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            val hasWritePerm = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasWritePerm) {
                pendingLegacyDownload = PendingDownload(dataUrl, filename, mimeType)
                legacyStoragePermLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                return
            }
        }

        val commaIdx = dataUrl.indexOf(',')
        if (commaIdx <= 0) {
            Toast.makeText(this, "잘못된 파일 데이터입니다.", Toast.LENGTH_SHORT).show()
            return
        }

        val header = dataUrl.substring(0, commaIdx)
        val body = dataUrl.substring(commaIdx + 1)
        val resolvedMime = mimeType.ifBlank {
            header.removePrefix("data:").substringBefore(";").ifBlank { "application/octet-stream" }
        }
        val bytes = try {
            if (header.contains(";base64", ignoreCase = true)) {
                Base64.decode(body, Base64.DEFAULT)
            } else {
                URLDecoder.decode(body, "UTF-8").toByteArray(Charsets.UTF_8)
            }
        } catch (e: Exception) {
            Toast.makeText(this, "파일 디코딩에 실패했습니다.", Toast.LENGTH_SHORT).show()
            return
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, filename)
                    put(MediaStore.Downloads.MIME_TYPE, resolvedMime)
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    values
                ) ?: throw IllegalStateException("MediaStore insert failed")

                contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(bytes)
                } ?: throw IllegalStateException("OutputStream unavailable")

                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
            } else {
                @Suppress("DEPRECATION")
                val downloadsDir = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS
                )
                if (!downloadsDir.exists()) downloadsDir.mkdirs()
                val outFile = createUniqueFile(downloadsDir, filename)
                FileOutputStream(outFile).use { out ->
                    out.write(bytes)
                }
                MediaScannerConnection.scanFile(
                    this,
                    arrayOf(outFile.absolutePath),
                    arrayOf(resolvedMime),
                    null
                )
            }

            Toast.makeText(
                this,
                "다운로드 폴더에 저장되었습니다: $filename",
                Toast.LENGTH_LONG
            ).show()
        } catch (e: Exception) {
            Toast.makeText(this, "파일 저장에 실패했습니다: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun createUniqueFile(dir: File, filename: String): File {
        var candidate = File(dir, filename)
        if (!candidate.exists()) return candidate
        val dot = filename.lastIndexOf('.')
        val base = if (dot > 0) filename.substring(0, dot) else filename
        val ext = if (dot > 0) filename.substring(dot) else ""
        var counter = 1
        while (candidate.exists()) {
            candidate = File(dir, "${base}_($counter)$ext")
            counter++
        }
        return candidate
    }

    private fun extractFileName(
        url: String,
        contentDisposition: String?,
        mimeType: String
    ): String {
        if (!contentDisposition.isNullOrBlank()) {
            val utf8Match = Regex("filename\\*=UTF-8''([^;]+)", RegexOption.IGNORE_CASE)
                .find(contentDisposition)
            if (utf8Match != null) {
                val decoded = try {
                    URLDecoder.decode(utf8Match.groupValues[1].trim('"', ' '), "UTF-8")
                } catch (_: Exception) {
                    null
                }
                if (!decoded.isNullOrBlank()) return sanitizeFileName(decoded)
            }

            val basicMatch = Regex("filename=\"?([^\";]+)\"?", RegexOption.IGNORE_CASE)
                .find(contentDisposition)
            if (basicMatch != null) {
                val name = basicMatch.groupValues[1].trim()
                if (name.isNotBlank()) return sanitizeFileName(name)
            }
        }

        if (!url.startsWith("data:") && !url.startsWith("blob:")) {
            val guessed = URLUtil.guessFileName(url, contentDisposition, mimeType)
            if (!guessed.isNullOrBlank()) return sanitizeFileName(guessed)
        }

        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        return when {
            mimeType.contains("png", ignoreCase = true) -> "라이트너_12등분_$timestamp.png"
            mimeType.contains("csv", ignoreCase = true) -> "라이트너암기장_$timestamp.csv"
            mimeType.contains("jpeg", ignoreCase = true) || mimeType.contains("jpg", ignoreCase = true) ->
                "라이트너_$timestamp.jpg"
            else -> "라이트너_파일_$timestamp"
        }
    }

    private fun sanitizeFileName(name: String): String {
        return name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
    }

    private fun guessMimeFromUrl(url: String): String {
        return when {
            url.startsWith("data:image/png") -> "image/png"
            url.startsWith("data:image/jpeg") -> "image/jpeg"
            url.startsWith("data:text/csv") -> "text/csv"
            else -> "application/octet-stream"
        }
    }

    private fun openExternalUri(uri: Uri) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "열 수 있는 앱이 없습니다.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack()
                    return
                }

                val now = System.currentTimeMillis()
                if (now - lastBackPressedAt < 2000L) {
                    finish()
                } else {
                    lastBackPressedAt = now
                    Toast.makeText(
                        this@MainActivity,
                        "뒤로 버튼을 한 번 더 누르면 앱이 종료됩니다.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        })
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
    }

    override fun onPause() {
        webView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        filePathCallback?.onReceiveValue(null)
        filePathCallback = null
        pendingWebPermissionRequest?.deny()
        pendingWebPermissionRequest = null
        webView.destroy()
        super.onDestroy()
    }
}
