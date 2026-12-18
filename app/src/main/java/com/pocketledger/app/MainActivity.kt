package com.pocketledger.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.view.WindowInsets
import android.webkit.DownloadListener
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.widget.Toast
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewClientCompat
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Thin native shell for the PocketLedger offline-first web app.
 *
 * - The whole UI lives in assets/index.html, served through a secure virtual
 *   https origin so localStorage works exactly like in a browser.
 * - User data (expenses, settings) is persisted by WebView localStorage, which
 *   Android stores as real files in the app-private data directory on the
 *   device, created on first launch. No account and no network required.
 * - A small JavascriptInterface ("AndroidBridge") lets the page save export
 *   files (CSV / JSON backup / PDF bills) into the user-visible Download
 *   folder, open external links (e.g. WhatsApp) in the proper apps, and run
 *   the optional "Sign in with Google" Drive backup flow (see GoogleOAuth).
 */
class MainActivity : Activity() {

    private lateinit var webView: WebView
    private var pendingFileUpload: ValueCallback<Array<Uri>>? = null
    private lateinit var googleOAuth: GoogleOAuth

    companion object {
        private const val ASSET_DOMAIN = "appassets.androidplatform.net"
        private const val FILE_CHOOSER_REQUEST = 1001
    }

    @SuppressLint("SetJavaScriptEnabled", "NewApi")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        googleOAuth = GoogleOAuth(this)

        webView = WebView(this)
        setContentView(webView)

        webView.settings.apply {
            javaScriptEnabled = true
            // THE requirement: localStorage backed by on-device files.
            domStorageEnabled = true
            databaseEnabled = true
            allowContentAccess = true
        }

        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        webView.setWebViewClient(object : WebViewClientCompat() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                // webkit 1.12+ takes the request Uri directly (String overload removed).
                return assetLoader.shouldInterceptRequest(request.url)
                    ?: super.shouldInterceptRequest(view, request)
            }

            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest
            ): Boolean {
                val url = request.url.toString()
                val internal = request.url.host == ASSET_DOMAIN ||
                    url.startsWith("about:") || url.startsWith("blob:") || url.startsWith("data:")
                return if (internal) {
                    false
                } else {
                    openExternally(url)
                    true
                }
            }
        })

        webView.setWebChromeClient(object : WebChromeClient() {
            // Lets the in-app "Restore backup" input open the system file picker.
            override fun onShowFileChooser(
                view: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                params: FileChooserParams?
            ): Boolean {
                pendingFileUpload = filePathCallback
                val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_MIME_TYPES, params?.acceptTypes ?: arrayOf("*/*"))
                }
                return try {
                    startActivityForResult(intent, FILE_CHOOSER_REQUEST)
                    true
                } catch (e: ActivityNotFoundException) {
                    pendingFileUpload = null
                    false
                }
            }
        })

        webView.addJavascriptInterface(AndroidBridge(this, googleOAuth), "AndroidBridge")

        // Safety net for any plain link-style download left in the page.
        webView.setDownloadListener(DownloadListener { url, _, _, _, _ ->
            if (url.startsWith("http://") || url.startsWith("https://")) {
                openExternally(url)
            }
        })

        // targetSdk 35 means edge-to-edge on Android 15+; pad for system bars.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            webView.setOnApplyWindowInsetsListener { v, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }

        webView.loadUrl("https://" + ASSET_DOMAIN + "/assets/index.html")
    }

    /** Handles the OAuth redirect coming back from the browser (singleTask). */
    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        val data = intent?.data ?: return
        if (googleOAuth.handlesRedirect(data)) {
            setIntent(intent)
            googleOAuth.completeSignIn(data) { ok, error ->
                webView.post {
                    val safe = (error ?: "failed").replace('"', '\'')
                    val payload = if (ok) "{\"ok\":true}" else "{\"ok\":false,\"error\":\"$safe\"}"
                    webView.evaluateJavascript(
                        "window.__onNativeGoogleAuth && window.__onNativeGoogleAuth(" + payload + ")",
                        null
                    )
                }
            }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != FILE_CHOOSER_REQUEST) return
        val callback = pendingFileUpload
        pendingFileUpload = null
        if (callback == null) return

        var picked: Array<Uri>? = null
        if (resultCode == RESULT_OK && data != null) {
            val single = data.dataString
            val clip = data.clipData
            picked = when {
                single != null -> arrayOf(Uri.parse(single))
                clip != null && clip.itemCount > 0 ->
                    Array(clip.itemCount) { i -> clip.getItemAt(i).uri }
                else -> null
            }
        }
        callback.onReceiveValue(picked)
    }

    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }

    private fun openExternally(url: String) {
        try {
            startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    .addCategory(Intent.CATEGORY_BROWSABLE)
            )
        } catch (e: Exception) {
            Toast.makeText(this, "No app found for this link", Toast.LENGTH_SHORT).show()
        }
    }
}

/**
 * Minimal "Sign in with Google" for the Drive app-folder backup:
 * OAuth2 authorization-code + PKCE (public client, no secret). The consent
 * screen is shown in the user's own browser — Google forbids OAuth inside
 * WebViews — and the redirect returns via the custom scheme declared in
 * AndroidManifest (derived at build time from the Android client ID in
 * assets/google-oauth.json).
 *
 * Only the "drive.appdata" scope is requested: a private backup file inside
 * the user's own Google Drive, invisible in normal Drive listings. Tokens
 * stay on this device (app-private SharedPreferences); nothing is sent to a
 * server of ours. Implemented with plain platform APIs, no extra SDK.
 */
class GoogleOAuth(private val activity: Activity) {

    private val prefs = activity.getSharedPreferences("pocketledger_gauth", Context.MODE_PRIVATE)

    @Volatile
    private var pendingVerifier: String? = null

    /** The Android-type OAuth client ID, or null when not configured. */
    val clientId: String? by lazy { readConfigClientId() }

    private val redirectUri: String?
        get() = clientId?.let { id ->
            Regex("com\\.googleusercontent\\.apps\\.\\d+").find(id)?.value
                ?.let { scheme -> scheme + ":/oauth2redirect" }
        }

    fun isConfigured(): Boolean = clientId != null && redirectUri != null

    fun isSignedIn(): Boolean = prefs.getString("refresh_token", null) != null

    fun handlesRedirect(uri: Uri): Boolean {
        val scheme = redirectUri?.substringBefore(':') ?: return false
        return uri.scheme == scheme
    }

    /** Opens the Google consent screen. Returns "OK" or "ERR:reason". */
    fun beginSignIn(): String {
        val id = clientId
        val redirect = redirectUri
        if (id == null || redirect == null) {
            return "ERR:Google sign-in is not configured (assets/google-oauth.json)"
        }
        return try {
            val verifier = newVerifier()
            pendingVerifier = verifier
            val url = "https://accounts.google.com/o/oauth2/v2/authorize" +
                "?client_id=" + enc(id) +
                "&redirect_uri=" + enc(redirect) +
                "&response_type=code" +
                "&scope=" + enc("https://www.googleapis.com/auth/drive.appdata") +
                "&code_challenge=" + enc(challengeOf(verifier)) +
                "&code_challenge_method=S256" +
                "&access_type=offline" +
                "&prompt=" + enc("consent select_account")
            activity.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    .addCategory(Intent.CATEGORY_BROWSABLE)
            )
            "OK"
        } catch (e: ActivityNotFoundException) {
            pendingVerifier = null
            "ERR:No browser app found to open Google sign-in"
        } catch (e: Exception) {
            pendingVerifier = null
            "ERR:" + (e.message ?: "failed to open browser")
        }
    }

    /** Exchanges the redirect code for tokens on a worker thread. */
    fun completeSignIn(uri: Uri, done: (Boolean, String?) -> Unit) {
        val error = uri.getQueryParameter("error")
        if (error != null) {
            pendingVerifier = null
            finish(done, false, error)
            return
        }
        val code = uri.getQueryParameter("code")
        val verifier = pendingVerifier
        val id = clientId
        val redirect = redirectUri
        pendingVerifier = null
        if (code == null || verifier == null || id == null || redirect == null) {
            finish(done, false, "sign-in expired, please try again")
            return
        }
        Thread {
            try {
                val form = "code=" + enc(code) +
                    "&client_id=" + enc(id) +
                    "&redirect_uri=" + enc(redirect) +
                    "&code_verifier=" + enc(verifier) +
                    "&grant_type=authorization_code"
                val json = JSONObject(postForm(TOKEN_URL, form))
                applyTokens(json)
                finish(done, true, null)
            } catch (e: Exception) {
                finish(done, false, e.message ?: "token exchange failed")
            }
        }.start()
    }

    /**
     * Synchronous token accessor for the JS bridge (runs on the JS-interface
     * binder thread, so the network refresh here is allowed).
     * Returns JSON text: {"token":"..."} or {"error":"..."}.
     */
    fun accessTokenJson(): String {
        val at = prefs.getString("access_token", null)
        val exp = prefs.getLong("expires_at_ms", 0L)
        if (at != null && System.currentTimeMillis() < exp - 60_000L) {
            return "{\"token\":\"" + at + "\"}"
        }
        val rt = prefs.getString("refresh_token", null)
            ?: return "{\"error\":\"signed-out\"}"
        val id = clientId ?: return "{\"error\":\"not-configured\"}"
        return try {
            val form = "refresh_token=" + enc(rt) +
                "&client_id=" + enc(id) +
                "&grant_type=refresh_token"
            val json = JSONObject(postForm(TOKEN_URL, form))
            applyTokens(json)
            "{\"token\":\"" + json.getString("access_token") + "\"}"
        } catch (e: Exception) {
            val msg = (e.message ?: "refresh failed").replace('"', '\'')
            "{\"error\":\"" + msg + "\"}"
        }
    }

    fun signOut() {
        prefs.edit().clear().apply()
    }

    private fun applyTokens(json: JSONObject) {
        val editor = prefs.edit()
        if (json.has("access_token")) {
            editor.putString("access_token", json.getString("access_token"))
            val expiresIn = json.optLong("expires_in", 3600L)
            editor.putLong("expires_at_ms", System.currentTimeMillis() + expiresIn * 1000L)
        }
        if (json.has("refresh_token")) {
            editor.putString("refresh_token", json.getString("refresh_token"))
        }
        editor.apply()
    }

    private fun finish(done: (Boolean, String?) -> Unit, ok: Boolean, error: String?) {
        activity.runOnUiThread { done(ok, error) }
    }

    private fun readConfigClientId(): String? {
        return try {
            val text = activity.assets.open("google-oauth.json")
                .bufferedReader().use { it.readText() }
            val value = JSONObject(text).optString("androidClientId", "")
            if (value.contains("apps.googleusercontent.com")) value else null
        } catch (e: Exception) {
            null
        }
    }

    companion object {
        private const val TOKEN_URL = "https://oauth2.googleapis.com/token"

        private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

        private fun newVerifier(): String {
            val bytes = ByteArray(32)
            SecureRandom().nextBytes(bytes)
            return Base64.encodeToString(
                bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP
            )
        }

        private fun challengeOf(verifier: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(verifier.toByteArray(Charsets.US_ASCII))
            return Base64.encodeToString(
                digest, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP
            )
        }

        private fun postForm(url: String, form: String): String {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 15000
            conn.readTimeout = 20000
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            conn.outputStream.use { it.write(form.toByteArray(Charsets.UTF_8)) }
            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() } ?: ""
            conn.disconnect()
            if (status !in 200..299) {
                val reason = try {
                    JSONObject(body).optString("error_description", "")
                } catch (e: Exception) {
                    ""
                }
                throw Exception(
                    "google-auth-" + status + ": " +
                        (if (reason.isBlank()) "token request failed" else reason)
                )
            }
            return body
        }
    }
}

/**
 * Exposed to the bundled page as window.AndroidBridge.
 * The page only ever loads from the trusted bundled-asset origin (never
 * remote content), so exposing this interface is safe.
 */
class AndroidBridge(
    private val activity: Activity,
    private val googleOAuth: GoogleOAuth
) {

    /** True when assets/google-oauth.json contains a real Android client ID. */
    @JavascriptInterface
    fun googleIsConfigured(): Boolean = googleOAuth.isConfigured()

    @JavascriptInterface
    fun googleIsSignedIn(): Boolean = googleOAuth.isSignedIn()

    /** Starts the browser-based Google consent flow; the result reaches the
     *  page through window.__onNativeGoogleAuth. */
    @JavascriptInterface
    fun googleSignIn(): String {
        activity.runOnUiThread {
            val result = googleOAuth.beginSignIn()
            if (!result.startsWith("OK")) {
                Toast.makeText(activity, result.removePrefix("ERR:"), Toast.LENGTH_LONG).show()
            }
        }
        return "OK"
    }

    /** Returns {"token":"..."} or {"error":"..."} as JSON text. */
    @JavascriptInterface
    fun googleGetAccessToken(): String = googleOAuth.accessTokenJson()

    @JavascriptInterface
    fun googleSignOut(): String {
        googleOAuth.signOut()
        return "OK"
    }

    /** Opens https links (e.g. wa.me) in external apps instead of the WebView. */
    @JavascriptInterface
    fun openExternal(url: String): String {
        return try {
            activity.runOnUiThread {
                try {
                    activity.startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse(url))
                            .addCategory(Intent.CATEGORY_BROWSABLE)
                    )
                } catch (e: Exception) {
                    Toast.makeText(activity, "No app found for this link", Toast.LENGTH_SHORT).show()
                }
            }
            "OK"
        } catch (e: Exception) {
            "ERR:" + (e.message ?: "failed")
        }
    }

    /**
     * Saves a base64-encoded file to the device storage.
     * Android 10+ : public Download/PocketLedger/ via MediaStore (no permission needed).
     * Android 7-9 : app-scoped Documents/PocketLedger folder (visible in file managers).
     * Returns "OK:<location>" or "ERR:<reason>" so the page can surface it in a toast.
     */
    @JavascriptInterface
    fun saveFile(fileName: String, base64Data: String, mimeType: String?): String {
        return try {
            val safeName = fileName.replace(Regex("[^A-Za-z0-9._ -]"), "_")
            val bytes = Base64.decode(base64Data, Base64.NO_WRAP)
            val location: String = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = activity.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
                    put(
                        MediaStore.MediaColumns.MIME_TYPE,
                        if (mimeType != null && mimeType.isNotBlank()) mimeType
                        else "application/octet-stream"
                    )
                    put(
                        MediaStore.MediaColumns.RELATIVE_PATH,
                        Environment.DIRECTORY_DOWNLOADS + "/PocketLedger"
                    )
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return "ERR:Could not create file in Download"
                val stream = resolver.openOutputStream(uri)
                    ?: return "ERR:Could not open file for writing"
                stream.use { it.write(bytes) }
                "Download/PocketLedger/" + safeName
            } else {
                @Suppress("DEPRECATION")
                val baseDir = activity.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)
                    ?: activity.filesDir
                val dir = File(baseDir, "PocketLedger")
                if (!dir.exists()) dir.mkdirs()
                FileOutputStream(File(dir, safeName)).use { it.write(bytes) }
                "Documents/PocketLedger/" + safeName
            }
            activity.runOnUiThread {
                Toast.makeText(activity, "Saved: " + location, Toast.LENGTH_LONG).show()
            }
            "OK:" + location
        } catch (e: Exception) {
            "ERR:" + (e.message ?: "save failed")
        }
    }
}