package com.sdm.app

import android.content.Context
import android.net.Uri
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicInteger

// Zero-dependency, O(1)-lookup ad, tracker, popunder & betting-overlay blocker.
// Loaded lazily only when the user opens Browser — zero cold-startup cost.
object AdBlock {
    private val emptyBytes = ByteArray(0)
    private val mediaExts = setOf("m3u8", "mpd", "ts", "m4s", "mp4", "m4v", "webm", "mkv", "mov", "mp3", "m4a", "aac", "ogg", "opus")

    // Exact domain or parent domain suffix match (zero allocations during lookup).
    private val blockedDomains: HashSet<String> by lazy {
        hashSetOf(
            // Major ad networks
            "doubleclick.net", "googlesyndication.com", "googleadservices.com", "adservice.google.com",
            "pagead2.googlesyndication.com", "securepubads.g.doubleclick.net", "tpc.googlesyndication.com",
            "ads.youtube.com", "adnxs.com", "rubiconproject.com", "pubmatic.com", "openx.net",
            "criteo.com", "criteo.net", "casalemedia.com", "adform.net", "serving-sys.com",
            "advertising.com", "amazon-adsystem.com", "moatads.com", "taboola.com", "outbrain.com",
            "revcontent.com", "mgid.com", "adskeeper.co.uk", "zedo.com", "bidvertiser.com",
            "media.net", "medianet.com", "yieldmo.com", "sharethrough.com", "smaato.net",
            "inmobi.com", "adcolony.com", "applovin.com", "vungle.com", "ironsrc.com",
            "chartboost.com", "tapjoy.com", "unityads.unity3d.com", "smartadserver.com",
            "teads.tv", "33across.com", "indexww.com", "lijit.com", "undertone.com",
            "triplelift.com", "spotxchange.com", "aniview.com", "connatix.com", "ezoic.net",
            // Popunder / streaming / adult / push-spam networks
            "popads.net", "popcash.net", "propellerads.com", "monetag.com", "exoclick.com",
            "exosrv.com", "exdynsrv.com", "realsrv.com", "magsrv.com", "pemsrv.com",
            "tsyndicate.com", "juicyads.com", "trafficjunky.net", "trafficfactory.biz",
            "adsterra.com", "effectivegatecpm.com", "highperformanceformat.com",
            "profitablegatecpm.com", "topcreativeformat.com", "a-ads.com", "clickadu.com",
            "hilltopads.com", "richads.com", "ad-maven.com", "admaven.com", "pushground.com",
            "evadav.com", "galaksion.com", "pushub.net", "onesignal.com", "subscribers.com",
            "izooto.com", "pushengage.com", "gravitec.net", "acscdn.com", "bmcdn6.com",
            "dolohen.com", "nap5k.com", "al5sm.com", "tzegilo.com", "vebahok.com",
            "pertawee.net", "whomeenoaglauns.com", "thaudray.com", "groleegni.net",
            "upskittyan.com", "luglawhaulsano.net", "outoctillerytor.com", "shoukigaigoors.net",
            "glizauvo.net", "tobaltoyon.com", "oamoabek.net", "dynsrvtbg.com", "tapioni.com",
            "onclickalgo.com", "onclickmax.com", "onclickperformance.com", "onclkds.com",
            "popunder.net", "popmyads.com", "zeropark.com", "plugrush.com", "ero-advertising.com",
            "adcash.com", "adtrue.com", "adxpansion.com", "trafficstars.com", "clickaine.com",
            "popin.cc", "clksite.com", "clkmon.com", "shorte.st", "ouo.io", "ouo.press",
            "linkvertise.com", "bc.vc", "adf.ly", "adfly.com", "propush.me", "notix.io",
            "webpushs.com", "sendpulse.com", "pushwoosh.com", "aimtell.com", "pushassist.com",
            "betting-ads.com", "myadcash.com", "rtbhouse.com", "adroll.com", "buysellads.com",
            "carbonads.com", "infolinks.com", "chitika.com", "revjet.com", "adblade.com",
            // Common betting / casino redirect hosts seen on streaming sites
            "1xbet.com", "1xbet.mobi", "1xbet.ng", "1xbet.in", "1xbet.np", "melbet.com",
            "betwinner.com", "parimatch.com", "mostbet.com", "linebet.com", "22bet.com",
            "4rabet.com", "1win.com", "1win.pro", "betway.com", "stake.com", "roobet.com",
            "bc.game", "dafabet.com", "megapari.com", "pin-up.bet", "pinup.bet",
            // Heavy trackers / analytics / session replay
            "analytics.google.com", "google-analytics.com", "googletagmanager.com",
            "clarity.ms", "hotjar.com", "mixpanel.com", "segment.io", "segment.com",
            "amplitude.com", "histats.com", "statcounter.com", "whos.amung.us",
            "mc.yandex.ru", "an.yandex.ru", "scorecardresearch.com", "quantserve.com",
            "branch.io", "adjust.com", "appsflyer.com", "kochava.com", "bugsnag.com",
            "newrelic.com", "nr-data.net", "pixel.facebook.com", "connect.facebook.net",
            "ads.twitter.com", "static.ads-twitter.com", "ads.tiktok.com", "analytics.tiktok.com",
            // Additional ad / popunder / anti-adblock networks observed on apnetv.xyz & streaming mirrors
            "pubfuture-ad.com", "pubfuture.com", "monetixads.com", "tagivi.com",
            "atrepsykayasth.com", "dangswentle.com", "exceptingpealstipulate.com",
            "irregularglancedyielded.com", "adsco.re", "bidgear.com", "mybid.io",
            "kadam.net", "doublepimp.com", "richinfo.co", "popmyads.com",
            "adreactor.com", "propellerclick.com", "propeller-tracking.com",
            "alwingulla.com", "highcpmgate.com", "profitabledisplaynetwork.com",
            "topcpmgate.com", "restorationrevenue.com", "pawns.app", "yllix.com",
            "realsrv.com", "tsyndicate.com", "popundertotal.com", "juicyads.com",
            "exosrv.com", "wpadmngr.com", "a-ads.com", "coinzilla.com"
        )
    }

    // Never block video/audio streams or major video CDNs.
    private val safeHosts = setOf(
        "googlevideo.com", "youtube.com", "youtu.be", "ytimg.com", "ggpht.com",
        "instagram.com", "cdninstagram.com", "fbcdn.net", "facebook.com",
        "tiktok.com", "tiktokcdn.com", "dailymotion.com", "dmcdn.net", "vimeo.com", "vimeocdn.com",
        "reddit.com", "redd.it", "v.redd.it", "twimg.com", "x.com", "twitter.com",
        "twitch.tv", "ttvnw.net", "bilibili.com", "hdslb.com"
    )

    private val blockedPathKeywords = arrayOf(
        "/pagead/", "/popunder", "/pop.js", "/pops.js", "/adserver", "/prebid",
        "/ads.js", "/ad.js", "/advert", "/ad_banner", "/adbanner", "/vast.xml", "/vmap.xml",
        "/syndication/", "/aclib.js", "/push-sw.js", "/showad.min.js", "/unit/pt.js",
        "/socialbar", "/inpagepush", "/interstitial",
        "1xbet", "gates-of-olympus", "melbet",
        "betwinner", "mostbet", "parimatch", "casino-bonus", "big-win-alert"
    )
    // Signature of rotating anti-adblock ad loaders (e.g. //d7oc8z3lu6svo.cloudfront.net/?lzcod=1740695).
    private val antiAdblockQuery = Regex("""^[a-z]{3,10}=\d{4,}$""", RegexOption.IGNORE_CASE)
    // Signature of rotating Adsterra popunder/social-bar scripts (e.g. /bc/52/8a/bc528a4c4213bdd09b229e2c4e31bba5.js).
    private val adsterraScriptPath = Regex("""^/[0-9a-f]{2}/[0-9a-f]{2}/[0-9a-f]{2}/[0-9a-f]{32}\.js$""", RegexOption.IGNORE_CASE)
    // Signature of rotating 32-hex loader scripts (e.g. tagivi.com/1/d6511d78c3de9cbde786fda8329e8874).
    private val hexLoaderPath = Regex("""^/\d{1,3}/[0-9a-f]{32}(?:\.js)?$""", RegexOption.IGNORE_CASE)
    // Signature of rotating Monetag/Adcash tags (e.g. fl.atrepsykayasth.com/raWCcv2ZJbbo/115623).
    private val rotatingTagPath = Regex("""^/[A-Za-z0-9_-]{10,18}/\d{5,8}$""")

    private val totalBlocked = AtomicInteger(0)
    @Volatile private var cachedEnabled: Boolean? = null
    @Volatile private var cachedAllowlist: Set<String>? = null

    fun isEnabled(context: Context): Boolean =
        cachedEnabled ?: context.getSharedPreferences("sdm", Context.MODE_PRIVATE).getBoolean("adblock", true).also {
            cachedEnabled = it
        }

    fun setEnabled(context: Context, enabled: Boolean) {
        cachedEnabled = enabled
        context.getSharedPreferences("sdm", Context.MODE_PRIVATE).edit().putBoolean("adblock", enabled).apply()
    }

    fun allowlist(context: Context): Set<String> =
        cachedAllowlist ?: context.getSharedPreferences("sdm", Context.MODE_PRIVATE)
            .getStringSet("adblock_allow", emptySet()).orEmpty().toHashSet().also { cachedAllowlist = it }

    fun isAllowlisted(context: Context, host: String?): Boolean {
        val h = normalizeHost(host) ?: return false
        return h in allowlist(context)
    }

    fun toggleAllowlist(context: Context, host: String): Boolean {
        val h = normalizeHost(host) ?: return false
        val prefs = context.getSharedPreferences("sdm", Context.MODE_PRIVATE)
        val set = HashSet(allowlist(context))
        val added = if (h in set) { set.remove(h); false } else { set.add(h); true }
        cachedAllowlist = set
        prefs.edit().putStringSet("adblock_allow", HashSet(set)).apply()
        return added
    }

    fun clearAllowlist(context: Context) {
        cachedAllowlist = emptySet()
        context.getSharedPreferences("sdm", Context.MODE_PRIVATE).edit().remove("adblock_allow").apply()
    }

    fun totalBlockedCount(context: Context): Int =
        context.getSharedPreferences("sdm", Context.MODE_PRIVATE).getInt("adblock_total", 0) + totalBlocked.get()

    fun flushStats(context: Context) {
        val delta = totalBlocked.getAndSet(0)
        if (delta <= 0) return
        val prefs = context.getSharedPreferences("sdm", Context.MODE_PRIVATE)
        prefs.edit().putInt("adblock_total", prefs.getInt("adblock_total", 0) + delta).apply()
    }

    fun recordBlocked() {
        totalBlocked.incrementAndGet()
    }

    internal fun normalizeHost(raw: String?): String? =
        raw?.trim()?.lowercase()?.removePrefix("www.")?.ifBlank { null }

    internal fun hostMatches(host: String, set: Set<String>): Boolean {
        var cur = host
        while (true) {
            if (cur in set) return true
            val dot = cur.indexOf('.')
            if (dot < 0 || dot >= cur.lastIndex) return false
            cur = cur.substring(dot + 1)
        }
    }

    internal fun shouldBlockHost(rawHost: String?): Boolean {
        val host = normalizeHost(rawHost) ?: return false
        if (hostMatches(host, safeHosts)) return false
        if (hostMatches(host, blockedDomains)) return true
        // Catch rotating mirror domains like "1xbet-np.xyz", "popads123.com", "adserver.site"
        if (host.startsWith("ads.") || host.startsWith("adserver.") || host.startsWith("popads.") ||
            host.startsWith("1xbet") || host.contains(".1xbet") ||
            host.startsWith("melbet") || host.startsWith("mostbet") || host.startsWith("betwinner")
        ) return true
        return false
    }

    internal fun shouldBlockUrl(target: Uri, pageHost: String?): Boolean {
        val targetHost = normalizeHost(target.host) ?: return false
        if (hostMatches(targetHost, safeHosts)) return false
        val path = target.path?.lowercase().orEmpty()
        val ext = path.substringAfterLast('.', "")
        // Never block actual media streams or segments.
        if (ext in mediaExts) return false
        if (shouldBlockHost(targetHost)) return true
        // Block rotating CloudFront/CDN anti-adblock loaders serving root "/?token=123456" scripts.
        if ((path.isEmpty() || path == "/") && antiAdblockQuery.matches(target.query.orEmpty()) &&
            (targetHost.endsWith(".cloudfront.net") || targetHost.endsWith(".akamaized.net") || targetHost.endsWith(".b-cdn.net"))) {
            return true
        }
        val sameSite = pageHost != null && (targetHost == pageHost || targetHost.endsWith(".$pageHost"))
        if (!sameSite) {
            if (adsterraScriptPath.matches(path) || hexLoaderPath.matches(path)) return true
            if (rotatingTagPath.matches(path) && targetHost.indexOf('.') >= 1) return true
            val lowerUrl = target.toString().lowercase()
            if (blockedPathKeywords.any { it in lowerUrl }) return true
        } else {
            if ("/popunder" in path || "/pagead/" in path || "/adserver" in path || "/ads.js" in path || "/aclib.js" in path) return true
        }
        return false
    }

    fun isAdNavigation(target: Uri): Boolean = shouldBlockHost(target.host) || run {
        val s = target.toString().lowercase()
        "1xbet" in s || "melbet" in s || "betwinner" in s || "mostbet" in s || "parimatch" in s || "popunder" in s
    }

    fun emptyResponse() = WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(emptyBytes))

    // Lightweight cosmetic CSS + popup trap neutralizer + debounced MutationObserver.
    // Specifically collapses late-injected SPA/obfuscated betting & casino toast overlays
    // (e.g., Gates of Olympus / 1XBET / Big Win Alert) without touching video players.
    val cosmeticJs: String = """
        (function(){
          try {
            if (!window.__sdmAdblock) {
              window.__sdmAdblock = true;
              window.open = function(){ return null; };
              if (!window.aclib) {
                var noop = function(){};
                window.aclib = { runPop:noop, runAutoTag:noop, runBanner:noop, runInterstitial:noop, runInPagePush:noop, runPopunder:noop, runNative:noop, runVideoSlider:noop };
              }
              if (window.Notification) {
                try { window.Notification.requestPermission = function(){ return Promise.resolve('denied'); }; } catch(e){}
              }
              var s = document.createElement('style');
              s.id = '__sdm_ab';
              s.textContent = [
                'ins.adsbygoogle,[data-ad-slot],[data-ad-client],[id^="google_ads_"],',
                '[id*="popunder"],[class*="popunder"],[class*="popup-ad"],[id*="popup-ad"],',
                '[class*="sticky-ad"],[class*="float-ad"],[class*="floating-ad"],[class*="bottom-ad"],',
                '[id*="ad-banner"],[class*="ad-banner"],[class*="ads-container"],[id*="ad-overlay"],',
                '[class*="ad-overlay"],[class*="toast-ad"],[class*="promo-popup"],[class*="bet-banner"],',
                '[id*="pubfuture"],[class*="pubfuture"],[id*="monetix"],[class*="monetix"],',
                'iframe[src*="doubleclick"],iframe[src*="googlesyndication"],iframe[src*="exoclick"],',
                'iframe[src*="magsrv"],iframe[src*="realsrv"],iframe[src*="adsterra"],iframe[src*="1xbet"],',
                'iframe[src*="pubfuture"],iframe[src*="monetix"],iframe[src*="tagivi"],',
                'a[href*="1xbet"],a[href*="melbet"],a[href*="betwinner"],a[href*="mostbet"],a[href*="parimatch"]',
                '{display:none!important;visibility:hidden!important;pointer-events:none!important;height:0!important;max-height:0!important;}'
              ].join('');
              (document.head || document.documentElement).appendChild(s);
            }
            var rx = /(1xbet|melbet|betwinner|mostbet|parimatch|big\s*win\s*alert|cashed\s*out\s*\$|gates\s*of\s*olympus|hit\s*the\s*reels|gods\s*are\s*generous|start\s*small\s*[—–-]\s*win\s*big|minimum\s*deposit|maximum\s*excitement|best\s*games\s*in|bet\s*now|claim\s*bonus|spin\s*to\s*win|play\s*now\s*→)/i;
            var badHref = /(1xbet|melbet|betwinner|mostbet|parimatch|popads|popcash|exoclick|adsterra|tagivi|onclickalgo|atrepsykayasth|exceptingpealstipulate|irregularglancedyielded)/i;
            function inFixedLayer(el) {
              var cur = el;
              for (var d = 0; cur && d < 6; d++, cur = cur.parentElement) {
                var pos = window.getComputedStyle(cur).position;
                if (pos === 'fixed' || pos === 'sticky') return true;
              }
              return false;
            }
            function hide(el) {
              el.__sdmHidden = true;
              el.style.setProperty('display','none','important');
              el.style.setProperty('visibility','hidden','important');
              el.style.setProperty('pointer-events','none','important');
            }
            function sweepRoot(root) {
              if (!root || !root.querySelectorAll) return;
              var vw = window.innerWidth || 360, vh = window.innerHeight || 640;
              var nodes = root.querySelectorAll('div,section,aside,a');
              for (var i = 0; i < nodes.length && i < 1200; i++) {
                var el = nodes[i];
                if (el.shadowRoot) sweepRoot(el.shadowRoot);
                if (el.__sdmHidden || el === document.body || el === document.documentElement) continue;
                if (el.tagName === 'A' && el.href && badHref.test(el.href)) {
                  hide(el);
                  continue;
                }
                var cs = window.getComputedStyle(el);
                if (cs.position === 'fixed') {
                  var zi = parseInt(cs.zIndex, 10) || 0;
                  var r = el.getBoundingClientRect();
                  // Collapse invisible full-screen click-hijack overlays injected by popunder scripts.
                  if (zi >= 999 && r.width >= vw * 0.7 && r.height >= vh * 0.5 &&
                      (el.innerText || '').trim().length === 0 &&
                      !el.querySelector('video,iframe,input,button,img,select,textarea')) {
                    hide(el);
                    continue;
                  }
                }
                var txt = (el.innerText || '').trim();
                if (txt.length === 0 || txt.length > 420 || !rx.test(txt)) continue;
                if (el.offsetHeight > 480) continue;
                if (el.querySelector('video,h1,iframe[src*="embed"],iframe[src*="player"]')) continue;
                if (!inFixedLayer(el)) continue;
                hide(el);
              }
            }
            function sweep() { sweepRoot(document); }
            sweep();
            if (!window.__sdmObserver && document.body) {
              var timer = null;
              window.__sdmObserver = new MutationObserver(function(){
                if (timer) return;
                timer = setTimeout(function(){ timer = null; sweep(); }, 100);
              });
              window.__sdmObserver.observe(document.body, { childList: true, subtree: true });
              [400, 1200, 2500, 4500].forEach(function(ms){ setTimeout(sweep, ms); });
            }
          } catch(e){}
        })();
    """.trimIndent()
}
