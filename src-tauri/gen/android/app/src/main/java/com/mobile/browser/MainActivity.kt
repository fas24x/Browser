package com.mobile.browser

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.os.Message
import android.util.Log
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
  private var isContentAttached: Boolean = false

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
    try {
      enableEdgeToEdge(
        statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
      )
    } catch (t: Throwable) {
      Log.w(TAG, "enableEdgeToEdge failed", t)
    }

    super.onCreate(savedInstanceState)
    ensureContainers()

    try {
      onBackPressedDispatcher.addCallback(
        this,
        object : OnBackPressedCallback(true) {
          override fun handleOnBackPressed() {
            try {
              if (isOverlayOpen) {
                emitToUi(JSONObject().put("type", "back_pressed"))
                return
              }
              val tabId = activeTabId
              val activeWv = if (tabId != null) tabWebViews[tabId] else null
              if (activeTabShowsPage && activeWv != null && activeWv.canGoBack()) {
                activeWv.goBack()
                return
              }
              if (activeTabShowsPage) {
                emitToUi(JSONObject().put("type", "back_pressed"))
                return
              }
            } catch (t: Throwable) {
              Log.w(TAG, "handleOnBackPressed error", t)
            }
            isEnabled = false
            onBackPressedDispatcher.onBackPressed()
            isEnabled = true
          }
        }
      )
    } catch (t: Throwable) {
      Log.w(TAG, "Failed to register back callback", t)
    }
  }

  private fun ensureContainers() {
    try {
      val density = resources.displayMetrics.density
      if (barHeightPx == 0 && density > 0f) {
        barHeightPx = (116f * density).roundToInt()
      }
      if (rootLayout == null) {
        rootLayout = FrameLayout(this).apply {
          setBackgroundColor(Color.parseColor("#0B0D12"))
          layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
          )
        }
      }
      if (tabContainer == null) {
        tabContainer = FrameLayout(this).apply {
          setBackgroundColor(Color.parseColor("#0B0D12"))
          visibility = View.INVISIBLE
        }
      }
      val root = rootLayout ?: return
      val tabs = tabContainer ?: return
      if (tabs.parent !== root) {
        (tabs.parent as? ViewGroup)?.removeView(tabs)
        root.addView(
          tabs,
          0,
          FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
          )
        )
      }
    } catch (t: Throwable) {
      Log.e(TAG, "ensureContainers failed", t)
    }
  }

  override fun onWebViewCreate(webView: WebView) {
    super.onWebViewCreate(webView)
    try {
      uiWebView = webView
      webView.setBackgroundColor(Color.TRANSPARENT)
      webView.isVerticalScrollBarEnabled = false
      webView.isHorizontalScrollBarEnabled = false
      webView.overScrollMode = View.OVER_SCROLL_NEVER
      ensureContainers()
    } catch (t: Throwable) {
      Log.e(TAG, "onWebViewCreate failed", t)
    }
  }

  override fun setContentView(view: View?) {
    if (view != null && view === uiWebView) {
      try {
        ensureContainers()
        val root = rootLayout
        if (root != null) {
          if (view.parent !== root) {
            (view.parent as? ViewGroup)?.removeView(view)
            root.addView(
              view,
              FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
              )
            )
          }
          if (!isContentAttached || root.parent == null) {
            (root.parent as? ViewGroup)?.removeView(root)
            super.setContentView(root)
            isContentAttached = true
            attachInsetsListener(root)
          }
          updateLayoutMode()
          return
        }
      } catch (t: Throwable) {
        Log.e(TAG, "Custom setContentView failed, falling back to super", t)
        try {
          (view.parent as? ViewGroup)?.removeView(view)
        } catch (_: Throwable) {}
      }
    }
    super.setContentView(view)
  }

  private fun attachInsetsListener(root: View) {
    try {
      ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
        try {
          val sysBars = insets.getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
          )
          val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
          topInsetPx = sysBars.top
          bottomInsetPx = sysBars.bottom
          imeBottomPx = ime.bottom
          updateLayoutMode()
          emitInsets()
        } catch (t: Throwable) {
          Log.w(TAG, "WindowInsets listener error", t)
        }
        insets
      }
      ViewCompat.requestApplyInsets(root)
    } catch (t: Throwable) {
      Log.w(TAG, "attachInsetsListener failed", t)
    }
  }

  @Keep
  fun handleBrowserCommand(payloadJson: String): String {
    return try {
      if (isFinishing || isDestroyed) {
        return JSONObject().put("ok", false).put("error", "Activity finishing").toString()
      }
      val cmd = JSONObject(payloadJson)
      val action = cmd.optString("action", "")
      runOnUiThread {
        try {
          if (!isFinishing && !isDestroyed) {
            dispatchCommandOnUiThread(action, cmd)
          }
        } catch (t: Throwable) {
          Log.e(TAG, "dispatchCommandOnUiThread failed for $action", t)
        }
      }
      JSONObject().put("ok", true).toString()
    } catch (t: Throwable) {
      Log.e(TAG, "handleBrowserCommand failed", t)
      JSONObject()
        .put("ok", false)
        .put("error", t.message ?: "Unknown error")
        .toString()
    }
  }

  private fun dispatchCommandOnUiThread(action: String, cmd: JSONObject) {
    ensureContainers()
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
        if (id.isNotEmpty()) navigateTab(id, url)
      }
      "go_back" -> {
        val id = cmd.optString("id")
        try {
          tabWebViews[id]?.let { wv ->
            if (wv.canGoBack()) wv.goBack()
          }
        } catch (t: Throwable) {
          Log.w(TAG, "go_back failed", t)
        }
      }
      "go_forward" -> {
        val id = cmd.optString("id")
        try {
          tabWebViews[id]?.let { wv ->
            if (wv.canGoForward()) wv.goForward()
          }
        } catch (t: Throwable) {
          Log.w(TAG, "go_forward failed", t)
        }
      }
      "reload" -> {
        val id = cmd.optString("id")
        try {
          tabWebViews[id]?.reload()
        } catch (t: Throwable) {
          Log.w(TAG, "reload failed", t)
        }
      }
      "stop_loading" -> {
        val id = cmd.optString("id")
        try {
          tabWebViews[id]?.stopLoading()
        } catch (t: Throwable) {
          Log.w(TAG, "stop_loading failed", t)
        }
      }
      "set_ui_state" -> {
        isOverlayOpen = cmd.optBoolean("overlayOpen", false)
        activeTabShowsPage = cmd.optBoolean("activeTabHasUrl", activeTabShowsPage)
        val barCss = cmd.optDouble("barHeightCssPx", 0.0)
        if (barCss > 0.0) {
          val density = resources.displayMetrics.density
          if (density > 0f) {
            barHeightPx = (barCss * density).toFloat().roundToInt()
          }
        }
        updateLayoutMode()
      }
      "set_desktop_mode" -> {
        val id = cmd.optString("id")
        val enabled = cmd.optBoolean("enabled", false)
        if (id.isNotEmpty()) setDesktopMode(id, enabled)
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
    ensureContainers()
    val host = tabContainer ?: return
    if (tabWebViews.containsKey(id)) {
      if (activate) switchTab(id)
      if (initialUrl.isNotEmpty()) navigateTab(id, initialUrl)
      return
    }

    val wv = try {
      WebView(this).apply {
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

        try {
          val cookieManager = CookieManager.getInstance()
          cookieManager.setAcceptCookie(true)
          cookieManager.setAcceptThirdPartyCookies(this, true)
        } catch (t: Throwable) {
          Log.w(TAG, "CookieManager init failed", t)
        }

        webViewClient = object : WebViewClient() {
          override fun shouldOverrideUrlLoading(
            view: WebView?,
            request: WebResourceRequest?
          ): Boolean {
            return try {
              val uri = request?.url ?: return false
              val scheme = uri.scheme?.lowercase() ?: return false
              if (scheme == "http" || scheme == "https" || scheme == "about" || scheme == "data" || scheme == "blob") {
                false
              } else {
                val intent = if (scheme == "intent") {
                  Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME)
                } else {
                  Intent(Intent.ACTION_VIEW, uri)
                }
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
                true
              }
            } catch (_: Throwable) {
              true
            }
          }

          override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
            super.onPageStarted(view, url, favicon)
            try {
              val currentUrl = url ?: ""
              if (currentUrl.isNotEmpty() && currentUrl != "about:blank") {
                tabHasUrl[id] = true
              }
              emitTabUpdate(id, view, isLoading = true, progress = 15, explicitUrl = currentUrl)
            } catch (t: Throwable) {
              Log.w(TAG, "onPageStarted error", t)
            }
          }

          override fun onPageFinished(view: WebView?, url: String?) {
            super.onPageFinished(view, url)
            try {
              val currentUrl = url ?: ""
              emitTabUpdate(id, view, isLoading = false, progress = 100, explicitUrl = currentUrl)
            } catch (t: Throwable) {
              Log.w(TAG, "onPageFinished error", t)
            }
          }

          override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
            super.doUpdateVisitedHistory(view, url, isReload)
            try {
              emitTabUpdate(id, view, isLoading = false, progress = null, explicitUrl = url)
            } catch (t: Throwable) {
              Log.w(TAG, "doUpdateVisitedHistory error", t)
            }
          }

          override fun onReceivedError(
            view: WebView?,
            request: WebResourceRequest?,
            error: WebResourceError?
          ) {
            super.onReceivedError(view, request, error)
            try {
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
            } catch (t: Throwable) {
              Log.w(TAG, "onReceivedError handler failed", t)
            }
          }
        }

        webChromeClient = object : WebChromeClient() {
          override fun onProgressChanged(view: WebView?, newProgress: Int) {
            super.onProgressChanged(view, newProgress)
            try {
              emitToUi(
                JSONObject()
                  .put("type", "tab_progress")
                  .put("id", id)
                  .put("progress", newProgress)
              )
            } catch (_: Throwable) {}
          }

          override fun onReceivedTitle(view: WebView?, title: String?) {
            super.onReceivedTitle(view, title)
            try {
              if (!title.isNullOrBlank()) {
                emitTabUpdate(id, view, isLoading = null, progress = null, explicitTitle = title)
              }
            } catch (_: Throwable) {}
          }

          override fun onCreateWindow(
            view: WebView?,
            isDialog: Boolean,
            isUserGesture: Boolean,
            resultMsg: Message?
          ): Boolean {
            return try {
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
                  try {
                    val targetUrl = request?.url?.toString()
                    if (!targetUrl.isNullOrBlank()) {
                      emitToUi(JSONObject().put("type", "open_new_tab").put("url", targetUrl))
                    }
                    popupBridge.destroy()
                  } catch (_: Throwable) {}
                  return true
                }
              }
              transport.webView = popupBridge
              resultMsg.sendToTarget()
              true
            } catch (t: Throwable) {
              Log.w(TAG, "onCreateWindow failed", t)
              false
            }
          }
        }
      }
    } catch (t: Throwable) {
      Log.e(TAG, "Failed to create tab WebView", t)
      return
    }

    tabWebViews[id] = wv
    tabDesktopMode[id] = desktopMode
    val hasUrl = initialUrl.isNotBlank() && initialUrl != "about:blank"
    tabHasUrl[id] = hasUrl

    try {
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
    } catch (t: Throwable) {
      Log.e(TAG, "Failed attaching/loading tab WebView", t)
    }
  }

  private fun switchTab(id: String) {
    try {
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
    } catch (t: Throwable) {
      Log.w(TAG, "switchTab failed", t)
    }
  }

  private fun closeTab(id: String) {
    try {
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
    } catch (t: Throwable) {
      Log.w(TAG, "closeTab failed", t)
    }
  }

  private fun navigateTab(id: String, url: String) {
    try {
      val wv = tabWebViews[id]
      if (wv == null) {
        createTabWebView(
          id,
          url,
          activate = (activeTabId == id || activeTabId == null),
          desktopMode = tabDesktopMode[id] == true
        )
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
    } catch (t: Throwable) {
      Log.w(TAG, "navigateTab failed", t)
    }
  }

  private fun setDesktopMode(id: String, enabled: Boolean) {
    try {
      tabDesktopMode[id] = enabled
      val wv = tabWebViews[id] ?: return
      wv.settings.userAgentString = if (enabled) desktopUa else defaultMobileUa
      wv.settings.useWideViewPort = true
      wv.settings.loadWithOverviewMode = true
      if (tabHasUrl[id] == true && !wv.url.isNullOrBlank()) {
        wv.reload()
      }
    } catch (t: Throwable) {
      Log.w(TAG, "setDesktopMode failed", t)
    }
  }

  private fun clearAllBrowserData() {
    try {
      val cookieManager = CookieManager.getInstance()
      cookieManager.removeAllCookies(null)
      cookieManager.flush()
    } catch (t: Throwable) {
      Log.w(TAG, "clear cookies failed", t)
    }
    for (wv in tabWebViews.values) {
      try {
        wv.clearCache(true)
        wv.clearHistory()
        wv.clearFormData()
      } catch (_: Throwable) {}
    }
    emitToUi(JSONObject().put("type", "data_cleared"))
  }

  private fun updateLayoutMode() {
    try {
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
    } catch (t: Throwable) {
      Log.w(TAG, "updateLayoutMode failed", t)
    }
  }

  private fun emitInsets() {
    try {
      val density = resources.displayMetrics.density
      if (density <= 0f) return
      emitToUi(
        JSONObject()
          .put("type", "insets")
          .put("top", topInsetPx / density)
          .put("bottom", bottomInsetPx / density)
          .put("ime", imeBottomPx / density)
      )
    } catch (_: Throwable) {}
  }

  private fun emitTabUpdate(
    id: String,
    view: WebView?,
    isLoading: Boolean?,
    progress: Int?,
    explicitUrl: String? = null,
    explicitTitle: String? = null
  ) {
    try {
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
    } catch (_: Throwable) {}
  }

  private fun emitToUi(payload: JSONObject) {
    try {
      val wv = uiWebView ?: return
      val encoded = JSONObject.quote(payload.toString())
      wv.post {
        try {
          wv.evaluateJavascript(
            "window.__onNativeBrowserEvent && window.__onNativeBrowserEvent($encoded);",
            null
          )
        } catch (_: Throwable) {}
      }
    } catch (_: Throwable) {}
  }

  override fun onPause() {
    super.onPause()
    try {
      activeTabId?.let { tabWebViews[it]?.onPause() }
    } catch (_: Throwable) {}
  }

  override fun onResume() {
    super.onResume()
    try {
      activeTabId?.let { tabWebViews[it]?.onResume() }
    } catch (_: Throwable) {}
  }

  override fun onDestroy() {
    for (wv in tabWebViews.values) {
      try {
        wv.stopLoading()
        wv.destroy()
      } catch (_: Throwable) {}
    }
    tabWebViews.clear()
    super.onDestroy()
  }

  companion object {
    private const val TAG = "NightBrowse"
  }
}
