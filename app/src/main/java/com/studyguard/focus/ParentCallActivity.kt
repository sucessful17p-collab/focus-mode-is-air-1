package com.studyguard.focus

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.net.Uri
import android.content.Intent
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient

/** Displays the paired server's call page and asks for Android media permissions on join. */
class ParentCallActivity : Activity() {
    companion object { const val EXTRA_URL = "parent_call_url"; const val EXTRA_AUTO_JOIN = "parent_auto_join"; private const val MEDIA_REQUEST = 4823 }
    private lateinit var web: WebView
    private lateinit var origin: Uri
    private var pending: PermissionRequest? = null
    private var requested = emptyArray<String>()
    private var autoJoinAttempted = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val url = intent.getStringExtra(EXTRA_URL) ?: run { finish(); return }
        val parsed = Uri.parse(url)
        if (parsed.scheme != "https" || parsed.host == null || parsed.path != "/parent/call.html" || parsed.userInfo != null) { finish(); return }
        origin = parsed
        setCallScreenActive(true)
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.allowFileAccess = false
        web.settings.allowContentAccess = false
        web.settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) {
                super.onPageFinished(view, url)
                if (!autoJoinAttempted && intent.getBooleanExtra(EXTRA_AUTO_JOIN, false) &&
                    ParentVideoCalls.canAutoAnswer(this@ParentCallActivity) && sameOrigin(Uri.parse(url)) && Uri.parse(url).path == "/parent/call.html") {
                    autoJoinAttempted = true
                    view.evaluateJavascript("document.getElementById('join')?.click()", null)
                }
            }
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = !sameOrigin(request.url) || request.url.path != "/parent/call.html"
            @Deprecated("Legacy navigation")
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean = !sameOrigin(Uri.parse(url)) || Uri.parse(url).path != "/parent/call.html"
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread {
                    if (!sameOrigin(request.origin)) { request.deny(); showCallToast("Camera and microphone were requested by an unexpected site."); return@runOnUiThread }
                    val resources = request.resources.filter { it == PermissionRequest.RESOURCE_AUDIO_CAPTURE || it == PermissionRequest.RESOURCE_VIDEO_CAPTURE }.toTypedArray()
                    if (resources.isEmpty()) { request.deny(); return@runOnUiThread }
                    val permissions = resources.map { if (it == PermissionRequest.RESOURCE_AUDIO_CAPTURE) Manifest.permission.RECORD_AUDIO else Manifest.permission.CAMERA }
                        .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }.distinct().toTypedArray()
                    if (permissions.isEmpty()) request.grant(resources)
                    else {
                        pending?.deny(); pending = request; requested = resources
                        requestPermissions(permissions, MEDIA_REQUEST)
                    }
                }
            }
            override fun onPermissionRequestCanceled(request: PermissionRequest) { if (pending == request) pending = null }
        }
        web.addJavascriptInterface(object {
            @JavascriptInterface fun closeCall() { runOnUiThread { finish() } }
        }, "StudyGuardCall")
        setContentView(web)
        web.loadUrl(url)
    }

    private fun effectivePort(uri: Uri): Int = if (uri.port >= 0) uri.port else if (uri.scheme.equals("https", true)) 443 else 80
    private fun sameOrigin(uri: Uri): Boolean = uri.scheme.equals(origin.scheme, true) && uri.host.equals(origin.host, true) && effectivePort(uri) == effectivePort(origin)

    private fun setCallScreenActive(active: Boolean) {
        getSharedPreferences("focus", MODE_PRIVATE).edit().putBoolean("parent_call_screen_active", active).commit()
        sendBroadcast(Intent(FocusAccessibilityService.ACTION_CALL_SCREEN_CHANGED).setPackage(packageName))
    }

    private fun showCallToast(message: String) {
        android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != MEDIA_REQUEST) return
        val request = pending ?: return
        pending = null
        val allowed = requested.filter {
            checkSelfPermission(if (it == PermissionRequest.RESOURCE_AUDIO_CAPTURE) Manifest.permission.RECORD_AUDIO else Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        }.toTypedArray()
        if (allowed.isEmpty()) {
            request.deny()
            showCallToast("Allow StudyGuard camera and microphone access in Android app permissions, then retry the call.")
        } else request.grant(allowed)
    }

    @Deprecated("Legacy back navigation")
    override fun onBackPressed() {
        if (::web.isInitialized) {
            web.evaluateJavascript("document.getElementById('end')?.click()", null)
            web.postDelayed({ if (!isFinishing) finish() }, 800)
        } else finish()
    }
    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations && pending == null && !isFinishing && ::web.isInitialized) {
            web.evaluateJavascript("document.getElementById('end')?.click()", null)
            web.postDelayed({ if (!isFinishing) finish() }, 800)
        }
    }
    override fun onDestroy() {
        pending?.deny(); pending = null
        if (::web.isInitialized) { web.loadUrl("about:blank"); web.removeAllViews(); web.destroy() }
        setCallScreenActive(false)
        super.onDestroy()
    }
}
