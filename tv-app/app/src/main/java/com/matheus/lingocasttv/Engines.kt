package com.matheus.lingocasttv

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.text.CueGroup
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView

interface EngineListener {
    fun onReady()
    fun onEnded()
    fun onError(msg: String)
    /** Legenda embutida no arquivo (quando não há .srt): texto atual ou "" */
    fun onEmbeddedText(text: String) {}
    /** Faixas carregadas: hasEnglishText = há legenda embutida em inglês */
    fun onTracks(hasText: Boolean, hasEnglishText: Boolean) {}
}

interface Engine {
    fun attach(box: FrameLayout)
    fun play()
    fun pause()
    val isPlaying: Boolean
    fun position(): Double
    fun duration(): Double
    fun seek(t: Double)
    fun setSpeed(s: Float)
    fun release()
    /** Durante o "segurar ←/→": pulos aproximados (mais rápidos) */
    fun setScrubbing(on: Boolean) {}
    /** Qualidade do vídeo (só YouTube): altura em linhas, 0 = automática */
    fun setQuality(h: Int) {}
}

/** Vídeo do pendrive: player nativo (Media3/ExoPlayer), leve e com aceleração de hardware. */
class LocalEngine(
    private val ctx: Context,
    private val uri: Uri,
    private val startAt: Double,
    private val useEmbeddedText: Boolean,
    private val l: EngineListener
) : Engine {
    // Guarda 20 s já lidos para trás: voltar para a fala anterior fica rápido
    private val exo = ExoPlayer.Builder(ctx)
        .setLoadControl(DefaultLoadControl.Builder().setBackBuffer(20_000, true).build())
        .setSeekBackIncrementMs(10_000).setSeekForwardIncrementMs(10_000)
        .build()
    private var readyOnce = false

    override fun attach(box: FrameLayout) {
        val pv = PlayerView(ctx)
        pv.useController = false
        pv.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        pv.subtitleView?.visibility = View.GONE   // a legenda é desenhada pelo app
        pv.isFocusable = false
        pv.keepScreenOn = true
        pv.player = exo
        box.addView(pv, FrameLayout.LayoutParams(-1, -1))

        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setPreferredAudioLanguage("en")
            .setPreferredTextLanguage("en")
            .setSelectUndeterminedTextLanguage(true)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !useEmbeddedText)
            .build()
        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY && !readyOnce) { readyOnce = true; l.onReady() }
                if (state == Player.STATE_ENDED) l.onEnded()
            }
            override fun onPlayerError(error: PlaybackException) {
                l.onError("Não consegui tocar este arquivo (${error.errorCodeName}).")
            }
            override fun onCues(cueGroup: CueGroup) {
                l.onEmbeddedText(cueGroup.cues.mapNotNull { it.text?.toString() }.joinToString(" ").trim())
            }
            override fun onTracksChanged(tracks: Tracks) {
                var hasText = false; var hasEn = false
                for (g in tracks.groups) {
                    if (g.type != C.TRACK_TYPE_TEXT) continue
                    for (i in 0 until g.length) {
                        hasText = true
                        val lang = g.getTrackFormat(i).language ?: "und"
                        if (lang.startsWith("en") || lang == "und") hasEn = true
                    }
                }
                l.onTracks(hasText, hasEn)
            }
        })
        exo.setSeekParameters(SeekParameters.EXACT)   // volta exatamente no início da fala
        exo.setMediaItem(MediaItem.fromUri(uri))
        exo.prepare()
        if (startAt > 0) exo.seekTo((startAt * 1000).toLong())
        exo.playWhenReady = true
    }

    fun disableEmbeddedText() {
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
    }

    override fun play() { exo.play() }
    override fun pause() { exo.pause() }
    override val isPlaying get() = exo.playWhenReady && exo.playbackState != Player.STATE_ENDED
    override fun position() = exo.currentPosition / 1000.0
    override fun duration(): Double = if (exo.duration > 0) exo.duration / 1000.0 else 0.0
    override fun seek(t: Double) { exo.seekTo((t.coerceAtLeast(0.0) * 1000).toLong()) }
    override fun setSpeed(s: Float) { exo.setPlaybackSpeed(s) }
    override fun release() { exo.release() }
    override fun setScrubbing(on: Boolean) {
        exo.setSeekParameters(if (on) SeekParameters.CLOSEST_SYNC else SeekParameters.EXACT)
    }
}

/**
 * Vídeo do YouTube: player oficial (IFrame) numa WebView, sem controles.
 * O tempo vem do JavaScript a cada 150 ms e é interpolado aqui.
 */
class YouTubeEngine(
    private val ctx: Context,
    private val videoId: String,
    private val startAt: Double,
    private val l: EngineListener
) : Engine {
    private lateinit var web: WebView
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var lastT = 0.0
    @Volatile private var lastAt = 0L
    @Volatile private var state = -1          // 1 = tocando, 2 = pausado, 0 = fim, 3 = carregando
    @Volatile private var dur = 0.0
    private var speed = 1f
    private var wantPlay = true
    private var readyOnce = false

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface", "AddJavascriptInterface")
    override fun attach(box: FrameLayout) {
        web = WebView(ctx)
        web.setBackgroundColor(Color.BLACK)
        web.isFocusable = false
        web.isFocusableInTouchMode = false
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.mediaPlaybackRequiresUserGesture = false
        web.webChromeClient = WebChromeClient()
        web.webViewClient = WebViewClient()
        web.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        web.addJavascriptInterface(Bridge(), "Android")
        box.addView(web, FrameLayout.LayoutParams(-1, -1))
        val html = """
<!DOCTYPE html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
<style>html,body{margin:0;height:100%;background:#000;overflow:hidden}#p{position:absolute;left:0;top:0;width:100%;height:100%}</style></head>
<body><div id="p"></div>
<script>
var player=null, ready=false, Q=${Store.ytQuality};
// O YouTube escolhe a qualidade pelo tamanho do player: aqui o player é montado
// no tamanho da qualidade pedida (ex.: 1920x1080 pixels reais) e esticado na tela.
function applyQ(h){
  Q=h; var el=document.getElementById('p'); if(!el) return;
  if(!h){ el.style.cssText='position:absolute;left:0;top:0;width:100%;height:100%'; return; }
  var dpr=window.devicePixelRatio||1, W=window.innerWidth, H=window.innerHeight;
  var w=Math.round(h*16/9/dpr), hh=Math.round(h/dpr), s=Math.min(W/w,H/hh);
  var left=Math.round((W-w*s)/2), top=Math.round((H-hh*s)/2);
  el.style.cssText='position:absolute;left:'+left+'px;top:'+top+'px;width:'+w+'px;height:'+hh+'px;transform-origin:0 0;transform:scale('+s+')';
  try{ if(player&&player.setPlaybackQuality) player.setPlaybackQuality(h>=1080?'hd1080':h>=720?'hd720':'large'); }catch(x){}
}
function onYouTubeIframeAPIReady(){
  player=new YT.Player('p',{width:'100%',height:'100%',videoId:'$videoId',
    playerVars:{autoplay:1,controls:0,rel:0,modestbranding:1,iv_load_policy:3,cc_load_policy:0,
      playsinline:1,fs:0,disablekb:1,start:${startAt.toInt()},vq:(Q>=1080?'hd1080':Q>=720?'hd720':'large'),
      origin:'https://matheus151.github.io'},
    events:{
      onReady:function(e){ready=true;applyQ(Q);try{e.target.unloadModule('captions');}catch(x){}
        e.target.playVideo();Android.onReady(e.target.getDuration()||0);},
      onStateChange:function(e){Android.onState(e.data, player.getCurrentTime()||0);
        if(e.data==1){try{player.unloadModule('captions');}catch(x){}}},
      onError:function(e){Android.onError(e.data);}
    }});
  setInterval(function(){
    if(ready && player && player.getCurrentTime){
      Android.onTime(player.getCurrentTime()||0, player.getPlayerState(), player.getDuration()||0);
    }},100);
}
</script>
<script src="https://www.youtube.com/iframe_api"></script>
</body></html>"""
        web.loadDataWithBaseURL("https://matheus151.github.io/", html, "text/html", "utf-8", null)
    }

    private inner class Bridge {
        @JavascriptInterface fun onReady(d: Double) {
            dur = d
            main.post { if (!readyOnce) { readyOnce = true; l.onReady() } }
        }
        @JavascriptInterface fun onState(s: Int, t: Double) {
            state = s; lastT = t; lastAt = SystemClock.elapsedRealtime()
            if (s == 0) main.post { l.onEnded() }
        }
        @JavascriptInterface fun onTime(t: Double, s: Int, d: Double) {
            lastT = t; lastAt = SystemClock.elapsedRealtime(); state = s
            if (d > 0) dur = d
        }
        @JavascriptInterface fun onError(code: Int) {
            val msg = when (code) {
                100 -> "Vídeo removido ou privado."
                101, 150, 152, 153 -> "O dono deste vídeo não permite tocar fora do YouTube."
                else -> "Erro do YouTube ($code)."
            }
            main.post { l.onError(msg) }
        }
    }

    private fun js(code: String) { main.post { web.evaluateJavascript("if(player){$code}", null) } }

    override fun play() { wantPlay = true; js("player.playVideo();") }
    override fun pause() { wantPlay = false; js("player.pauseVideo();") }
    override val isPlaying get() = if (state == 1 || state == 3) true else if (state == 2) false else wantPlay
    override fun position(): Double =
        if (state == 1) lastT + (SystemClock.elapsedRealtime() - lastAt) / 1000.0 * speed else lastT
    override fun duration() = dur
    override fun seek(t: Double) {
        val x = t.coerceAtLeast(0.0)
        lastT = x; lastAt = SystemClock.elapsedRealtime()
        js("player.seekTo($x,true);")
    }
    override fun setSpeed(s: Float) { speed = s; js("player.setPlaybackRate($s);") }
    override fun setQuality(h: Int) { main.post { web.evaluateJavascript("applyQ($h);", null) } }
    override fun release() {
        try {
            web.evaluateJavascript("if(player){player.stopVideo();}", null)
            (web.parent as? FrameLayout)?.removeView(web)
            web.destroy()
        } catch (_: Exception) { }
    }
}
