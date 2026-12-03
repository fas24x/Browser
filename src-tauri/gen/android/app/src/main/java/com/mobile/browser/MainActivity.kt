package com.mobile.browser

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Message
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.annotation.Keep
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONObject
import kotlin.math.max
import kotlin.math.roundToInt

class MainActivity : TauriActivity() {
  private var uiWebView: WebView? = null
  private var rootLayout: FrameLayout? = null
  private var tabContainer: FrameLayout? = null

  private val tabWebViews = LinkedHashMap<String, WebView>()
  private val tabHasUrl = HashMap<String, Boolean>()
  private val tabDesktopMode = HashMap<String, Boolean>()
  private var activeTabId: String? = null

  private var isOverlayOpen: Boolean = false
  private var activeTabShowsPage: Boolean = false
  private var barHeightPx: Int = 0
  private var topInsetPx: Int = 0
  private var bottomInsetPx: Int = 0
  private var imeBottomPx: Int = 0
  private var defaultMobileUa: String? = null

  private val desktopUa =
    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

  override fun onCreate(savedInstanceState: Bundle?) {
    enableEdgeToEdge(
      statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
      navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
    )
    super.onCreate(savedInstanceState)

    onBackPressedDispatcher.addCallback(
      this,
      object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
          if (isOverlayOpen) {
            emitToUi(JSONObject().put("type", "back_pressed"))
            return
          }
          val tabId = activeTabId
          val activeWv = if (tabId != null) tabWebViews[tabId] else null
          if (activeTabShowsPage && activeWv != null) {
            if (activeWv.canGoBack()) {
              activeWv.goBack()
            } else {
              emitToUi(JSONObject().put("type", "back_pressed"))
            }
            return
          }
          isEnabled = false
          onBackPressedDispatcher.onBackPressed()
          isEnabled = true
        }
      }
    )
  }

  override fun onWebViewCreate(webView: WebView) {
    super.onWebViewCreate(webView)
    uiWebView = webView
    webView.setBackgroundColor(Color.TRANSPARENT)
    webView.isVerticalScrollBarEnabled = false
    webView.isHorizontalScrollBarEnabled = false
    webView.overScrollMode = View.OVER_SCROLL_NEVER

    val density = resources.displayMetrics.density
    if (barHeightPx == 0) {
      barHeightPx = (116f * density).roundToInt()
    }

    (webView.parent as? ViewGroup)?.removeView(webView)

    val root = FrameLayout(this).apply {
      setBackgroundColor(Color.parseColor("#0B0D12"))
      layoutParams = ViewGroup.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT
      )
    }

    val tabsHost = FrameLayout(this).apply {
      setBackgroundColor(Color.parseColor("#0B0D12"))
      visibility = View.INVISIBLE
    }

    root.addView(
      tabsHost,
      FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT
      )
    )
    root.addView(
      webView,
      FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT
      )
    )

    rootLayout = root
    tabContainer = tabsHost
    setContentView(root)

    ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
      val sysBars = insets.getInsets(
        WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
      )
      val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
      topInsetPx = sysBars.top
      bottomInsetPx = sysBars.bottom
      imeBottomPx = ime.bottom
      updateLayoutMode()
      emitInsets()
      insets
    }
    ViewCompat.requestApplyInsets(root)
  }

  @Keep
  fun handleBrowserCommand(payloadJson: String): String {
    return try {
      val cmd = JSONObject(payloadJson)
      val action = cmd.optString("action", "")
      runOnUiThread {
        dispatchCommandOnUiThread(action, cmd)
      }
      JSONObject().put("ok", true).toString()
    } catch (e: Exception) {
      JSONObject()
        .put("ok", false)
        .put("error", e.message ?: "Unknown error")
        .toString()
    }
  }

  private fun dispatchCommandOnUiThread(action: String, cmd: JSONObject) {
    when (action) {
      "create_tab" -> {
        val id = cmd.optString("id")
        if (id.isEmpty()) return
        val url = cmd.optString("url", "")
        val activate = cmd.optBoolean("activate", true)
        val desktopMode = cmd.optBoolean("desktopMode", false)
        createTabWebView(id, url, activate, desktopMode)
      }
      "switch_tab" -> {
        val id = cmd.optString("id")
        if (id.isNotEmpty()) switchTab(id)
      }
      "close_tab" -> {
        val id = cmd.optString("id")
        if (id.isNotEmpty()) closeTab(id)
      }
      "navigate" -> {
        val id = cmd.optString("id")
        val url = cmd.optString("url", "")
        navigateTab(id, url)
      }
      "go_back" -> {
        val id = cmd.optString("id")
        tabWebViews[id]?.let { wv ->
          if (wv.canGoBack()) wv.goBack()
        }
      }
      "go_forward" -> {
        val id = cmd.optString("id")
        tabWebViews[id]?.let { wv ->
          if (wv.canGoForward()) wv.goForward()
        }
      }
      "reload" -> {
        val id = cmd.optString("id")
        tabWebViews[id]?.reload()
      }
      "stop_loading" -> {
        val id = cmd.optString("id")
        tabWebViews[id]?.stopLoading()
      }
      "set_ui_state" -> {
        isOverlayOpen = cmd.optBoolean("overlayOpen", false)
        activeTabShowsPage = cmd.optBoolean("activeTabHasUrl", activeTabShowsPage)
        val barCss = cmd.optDouble("barHeightCssPx", 0.0)
        if (barCss > 0.0) {
          val density = resources.displayMetrics.density
          barHeightPx = (barCss * density).toFloat().roundToInt()
        }
        updateLayoutMode()
      }
      "set_desktop_mode" -> {
        val id = cmd.optString("id")
        val enabled = cmd.optBoolean("enabled", false)
        setDesktopMode(id, enabled)
      }
      "clear_data" -> {
        clearAllBrowserData()
      }
      "request_insets" -> {
        emitInsets()
      }
    }
  }

  @SuppressLint("SetJavaScriptEnabled")
  private fun createTabWebView(
    id: String,
    initialUrl: String,
    activate: Boolean,
    desktopMode: Boolean
  ) {
    val host = tabContainer ?: return
    if (tabWebViews.containsKey(id)) {
      if (activate) switchTab(id)
      if (initialUrl.isNotEmpty()) navigateTab(id, initialUrl)
      return
    }

    val wv = WebView(this).apply {
      setBackgroundColor(Color.parseColor("#0B0D12"))
      isVerticalScrollBarEnabled = true
      isHorizontalScrollBarEnabled = false
      overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS

      settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        databaseEnabled = true
        useWideViewPort = true
        loadWithOverviewMode = true
        setSupportZoom(true)
        builtInZoomControls = true
        displayZoomControls = false
        mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        mediaPlaybackRequiresUserGesture = false
        javaScriptCanOpenWindowsAutomatically = true
        setSupportMultipleWindows(true)
        if (defaultMobileUa == null) {
          defaultMobileUa = userAgentString
        }
        if (desktopMode) {
          userAgentString = desktopUa
        }
      }

      val cookieManager = CookieManager.getInstance()
      cookieManager.setAcceptCookie(true)
      cookieManager.setAcceptThirdPartyCookies(this, true)

      webViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(
          view: WebView?,
          request: WebResourceRequest?
        ): Boolean {
          val uri = request?.url ?: return false
          val scheme = uri.scheme?.lowercase() ?: return false
          if (scheme == "http" || scheme == "https" || scheme == "about" || scheme == "data" || scheme == "blob") {
            return false
          }
          return try {
            val intent = if (scheme == "intent") {
              Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME)
            } else {
              Intent(Intent.ACTION_VIEW, uri)
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            true
          } catch (_: Exception) {
            true
          }
        }

        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
          super.onPageStarted(view, url, favicon)
          val currentUrl = url ?: ""
          if (currentUrl.isNotEmpty() && currentUrl != "about:blank") {
            tabHasUrl[id] = true
          }
          emitTabUpdate(id, view, isLoading = true, progress = 15, explicitUrl = currentUrl)
        }

        override fun onPageFinished(view: WebView?, url: String?) {
          super.onPageFinished(view, url)
          val currentUrl = url ?: ""
          emitTabUpdate(id, view, isLoading = false, progress = 100, explicitUrl = currentUrl)
        }

        override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
          super.doUpdateVisitedHistory(view, url, isReload)
          emitTabUpdate(id, view, isLoading = false, progress = null, explicitUrl = url)
        }

        override fun onReceivedError(
          view: WebView?,
          request: WebResourceRequest?,
          error: WebResourceError?
        ) {
          super.onReceivedError(view, request, error)
          if (request?.isForMainFrame == true) {
            val desc = error?.description?.toString() ?: "Failed to load page"
            val failedUrl = request.url?.toString() ?: ""
            emitToUi(
              JSONObject()
                .put("type", "tab_error")
                .put("id", id)
                .put("url", failedUrl)
                .put("message", desc)
            )
          }
        }
      }

      webChromeClient = object : WebChromeClient() {
        override fun onProgressChanged(view: WebView?, newProgress: Int) {
          super.onProgressChanged(view, newProgress)
          emitToUi(
            JSONObject()
              .put("type", "tab_progress")
              .put("id", id)
              .put("progress", newProgress)
          )
        }

        override fun onReceivedTitle(view: WebView?, title: String?) {
          super.onReceivedTitle(view, title)
          if (!title.isNullOrBlank()) {
            emitTabUpdate(id, view, isLoading = null, progress = null, explicitTitle = title)
          }
        }

        override fun onCreateWindow(
          view: WebView?,
          isDialog: Boolean,
          isUserGesture: Boolean,
          resultMsg: Message?
        ): Boolean {
          val hitExtra = view?.hitTestResult?.extra
          if (!hitExtra.isNullOrBlank() && (hitExtra.startsWith("http://") || hitExtra.startsWith("https://"))) {
            emitToUi(JSONObject().put("type", "open_new_tab").put("url", hitExtra))
            return false
          }
          val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
          val popupBridge = WebView(this@MainActivity)
          popupBridge.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
              v: WebView?,
              request: WebResourceRequest?
            ): Boolean {
              val targetUrl = request?.url?.toString()
              if (!targetUrl.isNullOrBlank()) {
                emitToUi(JSONObject().put("type", "open_new_tab").put("url", targetUrl))
              }
              popupBridge.destroy()
              return true
            }
          }
          transport.webView = popupBridge
          resultMsg.sendToTarget()
          return true
        }
      }
    }

    tabWebViews[id] = wv
    tabDesktopMode[id] = desktopMode
    val hasUrl = initialUrl.isNotBlank() && initialUrl != "about:blank"
    tabHasUrl[id] = hasUrl

    wv.visibility = if (activate) View.VISIBLE else View.GONE
    host.addView(
      wv,
      FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT
      )
    )

    if (activate) {
      switchTab(id)
    }

    if (hasUrl) {
      wv.loadUrl(initialUrl)
    }
  }

  private fun switchTab(id: String) {
    activeTabId = id
    for ((tabId, wv) in tabWebViews) {
      val isSelected = tabId == id
      wv.visibility = if (isSelected) View.VISIBLE else View.GONE
      if (isSelected) {
        wv.onResume()
        activeTabShowsPage = tabHasUrl[tabId] == true
        emitTabUpdate(tabId, wv, isLoading = false, progress = null)
      } else {
        wv.onPause()
      }
    }
    updateLayoutMode()
  }

  private fun closeTab(id: String) {
    val wv = tabWebViews.remove(id)
    tabHasUrl.remove(id)
    tabDesktopMode.remove(id)
    if (wv != null) {
      tabContainer?.removeView(wv)
      wv.stopLoading()
      wv.loadUrl("about:blank")
      wv.destroy()
    }
    if (activeTabId == id) {
      activeTabId = null
      activeTabShowsPage = false
    }
    updateLayoutMode()
  }

  private fun navigateTab(id: String, url: String) {
    val wv = tabWebViews[id]
    if (wv == null) {
      createTabWebView(id, url, activate = (activeTabId == id || activeTabId == null), desktopMode = tabDesktopMode[id] == true)
      return
    }
    val hasUrl = url.isNotBlank() && url != "about:blank"
    tabHasUrl[id] = hasUrl
    if (id == activeTabId) {
      activeTabShowsPage = hasUrl
      updateLayoutMode()
    }
    if (hasUrl) {
      wv.loadUrl(url)
    } else {
      wv.stopLoading()
      wv.loadUrl("about:blank")
    }
  }

  private fun setDesktopMode(id: String, enabled: Boolean) {
    tabDesktopMode[id] = enabled
    val wv = tabWebViews[id] ?: return
    wv.settings.userAgentString = if (enabled) desktopUa else defaultMobileUa
    wv.settings.useWideViewPort = true
    wv.settings.loadWithOverviewMode = true
    if (tabHasUrl[id] == true && !wv.url.isNullOrBlank()) {
      wv.reload()
    }
  }

  private fun clearAllBrowserData() {
    val cookieManager = CookieManager.getInstance()
    cookieManager.removeAllCookies(null)
    cookieManager.flush()
    for (wv in tabWebViews.values) {
      wv.clearCache(true)
      wv.clearHistory()
      wv.clearFormData()
    }
    emitToUi(JSONObject().put("type", "data_cleared"))
  }

  private fun updateLayoutMode() {
    val tabs = tabContainer ?: return
    val ui = uiWebView ?: return

    val showWebPage = !isOverlayOpen && activeTabShowsPage && activeTabId != null
    val imeActive = imeBottomPx > bottomInsetPx

    if (showWebPage) {
      tabs.visibility = View.VISIBLE
      val tabBottomMargin = if (imeActive) imeBottomPx else barHeightPx
      val tabLp = FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT
      ).apply {
        topMargin = topInsetPx
        bottomMargin = max(0, tabBottomMargin)
      }
      tabs.layoutParams = tabLp

      if (imeActive) {
        ui.visibility = View.GONE
      } else {
        ui.visibility = View.VISIBLE
        val uiLp = FrameLayout.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT,
          max(1, barHeightPx),
          Gravity.BOTTOM
        )
        ui.layoutParams = uiLp
      }
    } else {
      tabs.visibility = View.INVISIBLE
      ui.visibility = View.VISIBLE
      val uiLp = FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT
      )
      ui.layoutParams = uiLp
    }
  }

  private fun emitInsets() {
    val density = resources.displayMetrics.density
    if (density <= 0f) return
    emitToUi(
      JSONObject()
        .put("type", "insets")
        .put("top", topInsetPx / density)
        .put("bottom", bottomInsetPx / density)
        .put("ime", imeBottomPx / density)
    )
  }

  private fun emitTabUpdate(
    id: String,
    view: WebView?,
    isLoading: Boolean?,
    progress: Int?,
    explicitUrl: String? = null,
    explicitTitle: String? = null
  ) {
    val rawUrl = explicitUrl ?: view?.url ?: ""
    val cleanUrl = if (rawUrl == "about:blank") "" else rawUrl
    val title = explicitTitle ?: view?.title ?: ""

    val payload = JSONObject()
      .put("type", "tab_update")
      .put("id", id)
      .put("canGoBack", view?.canGoBack() ?: false)
      .put("canGoForward", view?.canGoForward() ?: false)

    if (cleanUrl.isNotEmpty()) {
      payload.put("url", cleanUrl)
    }
    if (title.isNotBlank() && title != "about:blank") {
      payload.put("title", title)
    }
    if (isLoading != null) {
      payload.put("isLoading", isLoading)
    }
    if (progress != null) {
      payload.put("progress", progress)
    }
    emitToUi(payload)
  }

  private fun emitToUi(payload: JSONObject) {
    val wv = uiWebView ?: return
    val encoded = JSONObject.quote(payload.toString())
    wv.post {
      wv.evaluateJavascript(
        "window.__onNativeBrowserEvent && window.__onNativeBrowserEvent($encoded);",
        null
      )
    }
  }

  override fun onPause() {
    super.onPause()
    activeTabId?.let { tabWebViews[it]?.onPause() }
  }

  override fun onResume() {
    super.onResume()
    activeTabId?.let { tabWebViews[it]?.onResume() }
  }

  override fun onDestroy() {
    for (wv in tabWebViews.values) {
      wv.stopLoading()
      wv.destroy()
    }
    tabWebViews.clear()
    super.onDestroy()
  }
}
