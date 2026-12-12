package app.peloskin.ui.settings

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import app.peloskin.data.store.SettingsStore
import app.peloskin.data.strava.StravaClient
import app.peloskin.data.strava.StravaStore
import app.peloskin.data.strava.StravaSync
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Strava's sign-in page, inside PeloSkin, so it works without a browser on the bike. Strava
 * sends the rider back to [StravaClient.Redirect], which is caught here rather than loaded.
 * Cookies are cleared afterwards so the next rider starts signed out.
 */
class StravaSignIn : ComponentActivity() {
    private lateinit var web: WebView
    private val state = UUID.randomUUID().toString()
    private var handled = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SettingsStore.init(this)
        val profileId = intent.getStringExtra(ProfileId) ?: return finish()
        web = WebView(this)
        web.setBackgroundColor(Color.WHITE)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                handle(profileId, request.url)

            @Deprecated("Used before Android 7")
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean = handle(profileId, Uri.parse(url))

            // In case a redirect slips past the checks above, catch it before it tries to load.
            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                if (url.startsWith(StravaClient.Redirect)) {
                    view.stopLoading()
                    handle(profileId, Uri.parse(url))
                }
            }
        }
        setContentView(web)
        web.loadUrl(StravaSync.client().authorizeUrl(state))
    }

    /** @return true when [uri] is Strava sending the rider back, which ends the sign-in. */
    private fun handle(profileId: String, uri: Uri): Boolean {
        if (!uri.toString().startsWith(StravaClient.Redirect)) return false
        if (handled) return true
        handled = true
        val code = uri.getQueryParameter("code")
        val scope = uri.getQueryParameter("scope").orEmpty()
        when {
            uri.getQueryParameter("state") != state -> done("Strava sign-in didn't match. Try again.")
            uri.getQueryParameter("error") != null || code == null -> done("Strava wasn't connected")
            "activity:write" !in scope.split(',') -> done("PeloSkin needs permission to upload your activities")
            else -> lifecycleScope.launch {
                val link = withContext(Dispatchers.IO) { StravaSync.client().exchange(code, scope) }
                if (link == null) {
                    done("Couldn't reach Strava. Try again.")
                } else {
                    StravaStore.setLink(profileId, link)
                    done("Connected as ${link.athleteName}")
                }
            }
        }
        return true
    }

    private fun done(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        finish()
    }

    override fun onDestroy() {
        CookieManager.getInstance().removeAllCookies(null)
        WebStorage.getInstance().deleteAllData()
        if (::web.isInitialized) web.destroy()
        super.onDestroy()
    }

    companion object {
        const val ProfileId = "profileId"
    }
}
