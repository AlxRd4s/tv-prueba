@file:Suppress("PackageName", "PackageNaming")

package com.FajardoTV

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.core.content.edit
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.UnrecognizedInputFormatException
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.ui.PlayerView
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

data class Canal(val nombre: String, val url: String)

class MainActivity : Activity() {

    private val TAG = "FajardoTV"

    // ====== LO QUE PUEDES CAMBIAR ======

    // Tu lista de canales (gist). Sin nombre de archivo y sin "/" al final.
    private val urlLista =
        "https://gist.githubusercontent.com/AlxRd4s/3f4a704a1f944ac558a584d4370f23f8/raw"

    private val segundosMinimos = 3L      // minimo que se ve la imagen de inicio
    private val segundosMaximos = 20L     // maximo antes de quitarla igual
    private val segundosRevision = 300L   // cada cuanto revisa cambios en la lista (5 min)

    // Optimizacion para TV con poca RAM (500 MB). Sube a 1920x1080 si tu TV lo aguanta.
    private val maxAnchoVideo = 1280
    private val maxAltoVideo = 720

    // Buffer de red: arranque rapido (4 s) y luego hasta 60 s por delante para que el canal
    // no llegue a 0 s, con un tope de RAM para no ahogar TVs de 512 MB.
    private val limiteBufferBytes = 32 * 1024 * 1024
    private val bufferMinimoMs = 4_000
    private val bufferMaximoMs = 60_000

    // Contador de internet (esquina superior derecha)
    private val mostrarSegundosBuffer = true  // muestra tambien los segundos de video ya descargados

    private val userAgent =
        "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/124.0 Safari/537.36"

    // ===================================

    private lateinit var raiz: FrameLayout
    private lateinit var playerView: PlayerView
    private lateinit var splash: ImageView
    private lateinit var banner: TextView
    private lateinit var panel: LinearLayout
    private lateinit var listaView: ListView
    private lateinit var adaptador: ArrayAdapter<String>
    private lateinit var btnRefresco: TextView
    private lateinit var contadorRed: TextView

    // Reproductores: Activo y Precarga (Ping-Pong para cambio instantáneo)
    private var playerActual: ExoPlayer? = null
    private var playerPreload: ExoPlayer? = null
    private var indicePreload = -1
    private var preloadListo = false
    private var tiempoPrecarga = 0L
    private var saltosDePrecargaFallida = 0

    // Detección de congelamiento o canal mudo/atascado
    private var intentosRecuperacion = 0

    // Conjunto de URLs de canales caídos para no perder tiempo ni RAM en ellos
    private val canalesRotos = HashSet<String>()

    // Caché de resoluciones de enlaces redirigidos (jmp2.uk, FAST, tokenizados)
    private val urlResueltas = ConcurrentHashMap<String, String>()

    // Caché del tipo real de contenido cuando un enlace sin extensión resultó ser HLS.
    // Evita repetir la petición fallida cada vez que se refresca el canal.
    private val mimePorUrl = ConcurrentHashMap<String, String>()

    private val main = Handler(Looper.getMainLooper())

    private var activo = false
    private var minimoCumplido = false
    private var videoListo = false

    // Control de reintentos suaves (429 / lista HLS detenida) y arranque del canal actual
    private var canalArranco = false          // true cuando el canal actual ya llego a READY
    private var reintentosLimite = 0
    private var intentoHlsForzado = false      // reintento unico tratando un enlace sin extension como HLS
    private val reintentoDiferidoRunnable = Runnable { if (activo) recargarCanalSilencioso() }

    private var canales: List<Canal> = emptyList()
    private var indice = 0
    private var anterior = -1
    private var generacion = 0
    private val digitos = StringBuilder()

    // Manejo de pulsación de OK/ENTER: 1 clic refresca, 2 clics rápidos abren la lista
    private var ultimoClickOk = 0L
    private val ejecutarRefrescoOkRunnable = Runnable {
        recargarCanalSilencioso()
    }

    // ---------- Contador de internet (Mbps) ----------
    // Cuenta los bytes REALES que baja la red (solo trafico de red, no cache) y los promedia
    // en una ventana de 5 s para que no salte con cada segmento HLS.
    private val bytesRecibidos = AtomicLong(0L)
    private val bytesPorSegundo = LongArray(5)
    private var ranura = 0

    @OptIn(UnstableApi::class)
    private fun crearContadorTransfer(): TransferListener {
        return object : TransferListener {
            override fun onTransferInitializing(
                source: DataSource, dataSpec: DataSpec, isNetwork: Boolean
            ) {
            }

            override fun onTransferStart(
                source: DataSource, dataSpec: DataSpec, isNetwork: Boolean
            ) {
            }

            override fun onBytesTransferred(
                source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int
            ) {
                if (isNetwork) bytesRecibidos.addAndGet(bytesTransferred.toLong())
            }

            override fun onTransferEnd(
                source: DataSource, dataSpec: DataSpec, isNetwork: Boolean
            ) {
            }
        }
    }

    private val contadorTransfer by lazy { crearContadorTransfer() }

    @OptIn(UnstableApi::class)
    private fun crearHttpDataSourceFactory(): DefaultHttpDataSource.Factory {
        return DefaultHttpDataSource.Factory()
            .setUserAgent(userAgent)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(10_000)
            .setReadTimeoutMs(15_000)
            .setTransferListener(contadorTransfer)
    }

    private val httpDataSourceFactory by lazy {
        crearHttpDataSourceFactory()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val insetsController = WindowCompat.getInsetsController(window, window.decorView)
        insetsController.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        insetsController.hide(WindowInsetsCompat.Type.systemBars())

        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()

        raiz = FrameLayout(this)
        raiz.setBackgroundColor(Color.BLACK)

        // PlayerView con SurfaceView nativo de hardware (cero copia a GPU, vital para Android 9 TV)
        // Usamos Color.TRANSPARENT para que el fondo del View no tape el lienzo de SurfaceView
        playerView = PlayerView(this)
        playerView.setBackgroundColor(Color.TRANSPARENT)
        playerView.setShutterBackgroundColor(Color.BLACK)
        playerView.useController = false
        playerView.isFocusable = false
        playerView.setKeepScreenOn(true)

        // Cartel con numero y nombre del canal
        banner = TextView(this)
        banner.setTextColor(Color.WHITE)
        banner.textSize = 28f
        banner.setTypeface(null, Typeface.BOLD)
        banner.setBackgroundColor(Color.argb(170, 0, 0, 0))
        banner.setPadding(dp(20), dp(10), dp(20), dp(10))
        banner.isVisible = false

        // Contador de internet: pequeño, delgado, sin fondo y con numeros blancos
        // Contador de internet
        contadorRed = TextView(this)
        contadorRed.setTextColor(Color.WHITE)
        contadorRed.textSize = 20f
        contadorRed.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        contadorRed.includeFontPadding = false
        contadorRed.setPadding(dp(8), dp(3), dp(8), dp(3))
        contadorRed.background = android.graphics.drawable.GradientDrawable().apply {
            setColor(Color.argb(110, 0, 0, 0))
            cornerRadius = dp(6).toFloat()
        }
        contadorRed.setShadowLayer(10f, 0f, 0f, Color.BLACK)
        contadorRed.text = "0.0 Mbps"
        contadorRed.isFocusable = false

        // Botón invisible que actúa como target de refresco si se requiere
        btnRefresco = TextView(this)
        btnRefresco.setText(R.string.refrescar)
        btnRefresco.visibility = View.GONE
        btnRefresco.isFocusable = false
        btnRefresco.isClickable = true
        btnRefresco.setOnClickListener {
            recargarCanalSilencioso()
        }

        // Panel con la lista de canales
        panel = LinearLayout(this)
        panel.orientation = LinearLayout.VERTICAL
        panel.setBackgroundColor(Color.argb(230, 10, 10, 10))
        panel.setPadding(dp(16), dp(24), dp(16), dp(16))
        panel.isVisible = false

        val titulo = TextView(this)
        titulo.setText(R.string.canales)
        titulo.setTextColor(Color.WHITE)
        titulo.textSize = 26f
        titulo.setTypeface(null, Typeface.BOLD)
        titulo.setPadding(dp(12), 0, 0, dp(12))
        panel.addView(titulo)

        adaptador = object : ArrayAdapter<String>(
            this, android.R.layout.simple_list_item_1, ArrayList<String>()
        ) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getView(position, convertView, parent) as TextView
                v.setTextColor(Color.WHITE)
                v.textSize = 22f
                v.setPadding(dp(12), dp(12), dp(12), dp(12))
                return v
            }
        }
        listaView = ListView(this)
        listaView.divider = null
        listaView.adapter = adaptador
        listaView.setOnItemClickListener { _, _, pos, _ ->
            ocultarLista()
            ponerCanal(pos, true)
        }
        panel.addView(
            listaView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        // Imagen de inicio
        splash = ImageView(this)
        splash.setImageResource(R.drawable.inicio)
        splash.scaleType = ImageView.ScaleType.CENTER_CROP
        splash.setBackgroundColor(Color.BLACK)

        val total = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        )
        val bannerParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        bannerParams.gravity = Gravity.TOP or Gravity.START
        bannerParams.setMargins(dp(40), dp(30), 0, 0)

        val contadorParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        contadorParams.gravity = Gravity.TOP or Gravity.END
        contadorParams.setMargins(0, dp(20), dp(32), 0)

        val btnParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        btnParams.gravity = Gravity.BOTTOM or Gravity.END
        btnParams.setMargins(0, 0, dp(24), dp(20))

        val panelParams = FrameLayout.LayoutParams(dp(420), ViewGroup.LayoutParams.MATCH_PARENT)
        panelParams.gravity = Gravity.START

        raiz.addView(playerView, total)
        raiz.addView(banner, bannerParams)
        raiz.addView(contadorRed, contadorParams)
        raiz.addView(btnRefresco, btnParams)
        raiz.addView(panel, panelParams)
        raiz.addView(splash, total)
        setContentView(raiz)
    }

    override fun onStart() {
        super.onStart()
        activo = true

        if (splash.isVisible) {
            minimoCumplido = false
            videoListo = false
            main.postDelayed({
                minimoCumplido = true
                quitarSplash()
            }, segundosMinimos * 1000)
            main.postDelayed({
                minimoCumplido = true
                videoListo = true
                quitarSplash()
            }, segundosMaximos * 1000)
        }
        iniciarContador()
        iniciar()
    }

    override fun onStop() {
        super.onStop()
        activo = false
        detenerVigilanteCongelamiento()
        main.removeCallbacksAndMessages(null)
        cancelarPrecarga()
        playerActual?.release()
        playerActual = null
        playerPreload?.release()
        playerPreload = null
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Si el sistema operativo tiene poca RAM, cancelamos la precarga de fondo inmediatamente
        if (level >= TRIM_MEMORY_RUNNING_LOW) {
            cancelarPrecarga()
            urlResueltas.clear()
        }
    }

    private fun quitarSplash() {
        if (minimoCumplido && videoListo && splash.isVisible) {
            splash.animate()
                .alpha(0f)
                .setDuration(600)
                .withEndAction {
                    splash.isVisible = false
                    splash.setImageDrawable(null) // libera el bitmap de la RAM
                }
                .start()
        }
    }

    private fun aviso(texto: String) {
        Toast.makeText(this, texto, Toast.LENGTH_LONG).show()
    }

    private val actualizarContadorRunnable = object : Runnable {
        override fun run() {
            if (!activo) return
            ranura = (ranura + 1) % bytesPorSegundo.size
            bytesPorSegundo[ranura] = bytesRecibidos.getAndSet(0L)
            val mbps = bytesPorSegundo.sum() * 8.0 / bytesPorSegundo.size / 1_000_000.0
            contadorRed.text = if (mostrarSegundosBuffer) {
                val seg = (playerActual?.totalBufferedDuration ?: 0L) / 1000
                String.format(Locale.US, "%.1f Mbps | %ds", mbps, seg)
            } else {
                String.format(Locale.US, "%.1f Mbps", mbps)
            }
            main.postDelayed(this, 1000)
        }
    }

    private fun iniciarContador() {
        main.removeCallbacks(actualizarContadorRunnable)
        bytesPorSegundo.fill(0L)
        bytesRecibidos.set(0L)
        main.postDelayed(actualizarContadorRunnable, 1000)
    }

    // ---------- Vigilante de Congelamiento y Fallas de Reproducción ----------

    private var ultimoPosicionVideo = -1L
    private var segundosAtascado = 0

    private val vigilanteCongelamientoRunnable = object : Runnable {
        override fun run() {
            if (!activo) return
            val p = playerActual
            if (p != null && p.playWhenReady) {
                val estado = p.playbackState
                val pos = p.currentPosition

                // Si está en buffering prolongado o la posición de reproducción se congela (imagen trabada con audio o muda)
                if (estado == Player.STATE_BUFFERING || (estado == Player.STATE_READY && pos == ultimoPosicionVideo && pos > 0)) {
                    segundosAtascado++
                    if (segundosAtascado == 3) {
                        Log.d(TAG, "Posible atasco: estado=$estado pos=$pos buf=${p.totalBufferedDuration}")
                    }
                    // 12 s si el canal ya habia arrancado; 30 s mientras todavia esta arrancando.
                    // Damos margen a TVs lentas que decodifican 1080p por hardware modesto; antes
                    // 6 s provocaba recargas constantes y el canal nunca terminaba de estabilizarse.
                    val limite = if (canalArranco) 12 else 30
                    if (segundosAtascado >= limite) {
                        segundosAtascado = 0
                        autoRecuperarOFallarAlSiguiente("Canal congelado")
                        return
                    }
                } else {
                    segundosAtascado = 0
                }
                ultimoPosicionVideo = pos
            } else {
                segundosAtascado = 0
            }
            main.postDelayed(this, 1000)
        }
    }

    private fun iniciarVigilanteCongelamiento() {
        detenerVigilanteCongelamiento()
        segundosAtascado = 0
        ultimoPosicionVideo = -1L
        main.postDelayed(vigilanteCongelamientoRunnable, 1000)
    }

    private fun detenerVigilanteCongelamiento() {
        main.removeCallbacks(vigilanteCongelamientoRunnable)
        segundosAtascado = 0
        ultimoPosicionVideo = -1L
    }

    private fun autoRecuperarOFallarAlSiguiente(razon: String) {
        val canalActual = canales.getOrNull(indice)
        val nombre = canalActual?.nombre ?: ""
        Log.w(TAG, "Recuperacion: $razon canal=$nombre intentos=$intentosRecuperacion reintentos=$reintentosLimite")

        // El servidor limita conexiones (HTTP 429) o no actualiza la lista HLS: NO saltar de
        // canal ni reintentar al instante (eso empeora el bloqueo). Esperar y reintentar el mismo.
        if ((razon.contains("429") || razon.contains("PlaylistStuck")) && reintentosLimite < 3) {
            reintentosLimite++
            main.removeCallbacks(reintentoDiferidoRunnable)
            main.postDelayed(reintentoDiferidoRunnable, 8000L * reintentosLimite)
            return
        }

        intentosRecuperacion++
        if (intentosRecuperacion == 1) {
            // Primer intento: recarga silenciosa del canal exacto sin mostrar mensajes en pantalla
            recargarCanalSilencioso()
        } else {
            // Si tras reintentar sigue atascado o falló: marcar roto y saltar automáticamente
            intentosRecuperacion = 0
            canalActual?.let {
                canalesRotos.add(it.url)
                urlResueltas.remove(it.url)
            }
            aviso("$nombre: $razon. Saltando al siguiente...")
            saltarAlSiguienteCanalFuncional()
        }
    }

    /**
     * Recarga el canal que estás viendo de forma completamente transparente y silenciosa,
     * idéntico a cuando abres el menú con OK y seleccionas el mismo canal.
     * Limpia la caché del decodificador y re-sintoniza sin mostrar avisos ni banners.
     */
    private fun recargarCanalSilencioso() {
        if (canales.isEmpty()) return
        val pos = indice.coerceIn(0, canales.size - 1)
        ponerCanal(pos, false)
    }

    private fun saltarAlSiguienteCanalFuncional() {
        if (!activo || canales.size < 2) return

        // Si ya hay un canal precargado y listo, cambiar instantáneamente a ese
        if (indicePreload != -1 && preloadListo) {
            ponerCanal(indicePreload, true)
            return
        }

        // Si no, buscar el próximo canal omitiendo los rotos
        var paso = 1
        var intentos = 0
        var destino = (indice + paso) % canales.size

        while (canalesRotos.contains(canales[destino].url) && intentos < canales.size - 1) {
            paso++
            destino = (indice + paso) % canales.size
            intentos++
        }

        ponerCanal(destino, true)
    }

    // ---------- Creación y Configuración de Reproductores ----------

    @OptIn(UnstableApi::class)
    private fun crearPlayer(esPreload: Boolean = false): ExoPlayer {
        // En Android 9 / TVs de bajos recursos:
        // 1. Desactivamos tunneling (causa número 1 de videos congelados en Android 9 TV)
        // 2. Habilitamos renderers de extensión (FFmpeg) sin preferirlos para todo: asi el
        //    video y el AAC siguen usando el decodificador de hardware, y solo el audio MPEG
        //    (MP2/MP3) cae en FFmpeg, que si entiende MPEG Layer I/II/III.
        // 3. Habilitamos fallback a decodificadores por software.
        // FabricaRenderers (Mp2AudioRenderer.kt) ademas bloquea MediaCodec para audio MPEG y
        // deja JLayer como ultimo respaldo si FFmpeg no estuviera disponible en el equipo.
        val renderersFactory = FabricaRenderers(this)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            .setEnableDecoderFallback(true)

        // Limitar la resolución máxima a 1080p (o 720p en precarga) para que chips modestos
        // no intenten reproducir flujos 4K/60fps que bloquean el decodificador de video
        val maxAncho = if (esPreload) 1280 else maxAnchoVideo
        val maxAlto = if (esPreload) 720 else maxAltoVideo

        val trackSelector = DefaultTrackSelector(this).apply {
            setParameters(
                buildUponParameters()
                    .setTunnelingEnabled(false) // Evita congelamiento de hardware en Android 9
                    .setMaxVideoSize(maxAncho, maxAlto) // Prefiere 720p para no saturar la GPU
                    // MUY IMPORTANTE: si el canal solo ofrece 1080p (muy comun en IPTV), permitir
                    // que se exceda el limite. Antes se descartaba la unica pista de video y el
                    // canal quedaba en negro aunque el audio sonara.
                    .setExceedVideoConstraintsIfNecessary(true)
                    .setForceLowestBitrate(esPreload) // Si es precarga, usar bitrate ligero
            )
        }

        // Arranque rapido (pocos segundos) y luego hasta 60 s de colchon por delante.
        // El tope de bytes evita que una TV de 512 MB se quede sin RAM.
        val minBuffer = if (esPreload) 4_000 else bufferMinimoMs
        val maxBuffer = if (esPreload) 15_000 else bufferMaximoMs
        val bufferPlayback = if (esPreload) 1_000 else 1_500
        val bufferAfterRebuffer = if (esPreload) 2_000 else 3_000

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ minBuffer,
                /* maxBufferMs = */ maxBuffer,
                /* bufferForPlaybackMs = */ bufferPlayback,
                /* bufferForPlaybackAfterRebufferMs = */ bufferAfterRebuffer
            )
            .setTargetBufferBytes(limiteBufferBytes) // tope duro de RAM del buffer
            .setPrioritizeTimeOverSizeThresholds(false) // respeta el tope de bytes
            .setBackBuffer(0, false) // en vivo no se guarda video ya visto
            .build()

        // Reintentos con espera progresiva. Antes se reintentaba cada 500 ms, lo que golpeaba
        // al servidor y empeoraba los bloqueos 429/403. Ahora 1 s, 2 s, 4 s, 8 s (maximo),
        // respetando la cabecera Retry-After cuando el servidor la envia.
        val loadErrorPolicy = object : DefaultLoadErrorHandlingPolicy(5) {
            override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
                val sugerido = super.getRetryDelayMsFor(loadErrorInfo)
                if (sugerido != C.TIME_UNSET) return sugerido
                val n = loadErrorInfo.errorCount.coerceIn(1, 4)
                return (1_000L shl (n - 1)).coerceAtMost(8_000L)
            }
        }

        // Extractor de MPEG-TS con ajustes conservadores. Los flags de deteccion de access
        // units y de keyframes no-IDR hacian que el decodificador de algunas TVs (Realtek)
        // recibiera cortes raros en streams con SPS/PPS imperfectos y provocaba tirones.
        // Dejamos que el extractor entregue los PES tal cual, que es lo mas compatible.
        val extractorsFactory = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)

        val mediaSourceFactory = DefaultMediaSourceFactory(httpDataSourceFactory, extractorsFactory)
            .setLoadErrorHandlingPolicy(loadErrorPolicy)

        return ExoPlayer.Builder(this, renderersFactory)
            .setTrackSelector(trackSelector)
            .setMediaSourceFactory(mediaSourceFactory)
            .setLoadControl(loadControl)
            .build()
    }

    private val listenerActual = object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            val nombreEstado = when (state) {
                Player.STATE_IDLE -> "IDLE"
                Player.STATE_BUFFERING -> "BUFFERING"
                Player.STATE_READY -> "READY"
                Player.STATE_ENDED -> "ENDED"
                else -> "?"
            }
            Log.d(TAG, "Estado=$nombreEstado pos=${playerActual?.currentPosition} buf=${playerActual?.totalBufferedDuration}")
            if (state == Player.STATE_READY) {
                videoListo = true
                canalArranco = true
                reintentosLimite = 0
                quitarSplash()
                saltosDePrecargaFallida = 0
                intentosRecuperacion = 0
                programarPrecarga()
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            for (grupo in tracks.groups) {
                val tipo = grupo.type
                for (i in 0 until grupo.length) {
                    val f = grupo.getTrackFormat(i)
                    Log.d(
                        TAG,
                        "Pista tipo=$tipo mime=${f.sampleMimeType} soportada=${grupo.isTrackSupported(i)} " +
                                "seleccionada=${grupo.isTrackSelected(i)} ${f.width}x${f.height} " +
                                "sr=${f.sampleRate} ch=${f.channelCount} codecs=${f.codecs}"
                    )
                }
            }
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int
        ) {
            Log.w(
                TAG,
                "Salto de posicion reason=$reason viejo=${oldPosition.positionMs} nuevo=${newPosition.positionMs} " +
                        "buf=${playerActual?.totalBufferedDuration}"
            )
        }

        override fun onPlayerError(error: PlaybackException) {
            val causa = error.cause
            val causaNombre = causa?.javaClass?.simpleName ?: ""
            if (causaNombre == "BehindLiveWindowException") {
                // Se quedó atrás de la transmisión en vivo: recargar silenciosamente
                recargarCanalSilencioso()
                return
            }

            // Muchos enlaces IPTV no terminan en .m3u8 y parecen archivos progresivos.
            // Si el primer intento falla al parsear el contenedor, reintentamos UNA vez
            // tratando la misma URL como manifiesto HLS. Se cachea para no repetir la prueba.
            val urlActual = canales.getOrNull(indice)?.url
            if (!intentoHlsForzado && urlActual != null && esErrorDeFormato(error)) {
                intentoHlsForzado = true
                mimePorUrl[urlActual] = MimeTypes.APPLICATION_M3U8
                reproducirEnActual(urlActual)
                return
            }
            // El reintento como HLS tampoco funciono: no dejamos cacheado un tipo equivocado,
            // para que la proxima sintonizacion vuelva a autodetectar el contenedor.
            if (intentoHlsForzado && urlActual != null && esErrorDeFormato(error)) {
                mimePorUrl.remove(urlActual)
            }

            val detalle = if (causa is HttpDataSource.InvalidResponseCodeException) {
                "HTTP ${causa.responseCode}"
            } else {
                causa?.javaClass?.simpleName ?: ""
            }

            // Canal caído o error de red: saltar automáticamente al siguiente canal funcional
            autoRecuperarOFallarAlSiguiente(detalle.ifEmpty { error.errorCodeName })
        }
    }

    private fun esErrorDeFormato(error: PlaybackException): Boolean {
        if (error.cause is UnrecognizedInputFormatException) return true
        return error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
                error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED
    }

    private val listenerPreload = object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            if (state == Player.STATE_READY) {
                preloadListo = true
                saltosDePrecargaFallida = 0
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            // El canal en precarga falló. Marcarlo como roto y saltar al siguiente automáticamente.
            val canalFallido = canales.getOrNull(indicePreload)
            if (canalFallido != null) {
                canalesRotos.add(canalFallido.url)
                urlResueltas.remove(canalFallido.url)
            }
            saltosDePrecargaFallida++
            cancelarPrecarga()

            // Si no hemos dado una vuelta completa a la lista de canales, intentar con el siguiente canal
            if (activo && saltosDePrecargaFallida < canales.size) {
                main.postDelayed(precargarRunnable, 500)
            }
        }
    }

    private fun configurarComoActual(p: ExoPlayer) {
        p.removeListener(listenerPreload)
        p.removeListener(listenerActual)
        p.addListener(listenerActual)
        p.volume = 1f
        playerView.player = p
        iniciarVigilanteCongelamiento()
    }

    private fun configurarComoPreload(p: ExoPlayer) {
        p.removeListener(listenerActual)
        p.removeListener(listenerPreload)
        p.addListener(listenerPreload)
        p.volume = 0f
    }

    // ---------- Lista de canales ----------

    private fun leerTexto(direccion: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL("$direccion?t=${System.currentTimeMillis()}")
                .openConnection() as HttpURLConnection
            conn.connectTimeout = 6000
            conn.readTimeout = 6000
            conn.inputStream.bufferedReader().use { it.readText() }
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    // Cada linea: Nombre|link   (las que empiezan con # se ignoran)
    private fun parsearLista(texto: String): List<Canal> =
        texto.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && it.contains("|") }
            .mapNotNull {
                val p = it.split("|", limit = 2)
                val nombre = p[0].trim()
                val url = p[1].trim().replace(Regex("\\s+"), "")
                if (nombre.isNotEmpty() && url.startsWith("http")) Canal(nombre, url) else null
            }
            .toList()

    private fun leerLista(): List<Canal>? =
        leerTexto(urlLista)?.let { parsearLista(it) }?.takeIf { it.isNotEmpty() }

    private fun iniciar() {
        Thread {
            val lista = leerLista()
            main.post {
                if (!activo) return@post
                if (lista == null) {
                    aviso("No se pudo leer la lista de canales. Reintentando...")
                    main.postDelayed({ if (activo) iniciar() }, 8000)
                    return@post
                }
                canales = lista
                val guardado = getSharedPreferences("tv", MODE_PRIVATE).getString("canal", null)
                val i = lista.indexOfFirst { it.nombre == guardado }
                indice = if (i >= 0) i else 0
                ponerCanal(indice, true)
                main.postDelayed(revision, segundosRevision * 1000)
            }
        }.start()
    }

    // Cada cierto tiempo revisa si cambio la lista en el gist
    private val revision = object : Runnable {
        override fun run() {
            if (!activo) return
            Thread {
                val lista = leerLista()
                main.post {
                    if (!activo || lista == null || lista == canales) return@post
                    val canalActual = canales.getOrNull(indice)
                    val nombre = canalActual?.nombre
                    val urlAnterior = canalActual?.url
                    canales = lista
                    canalesRotos.clear() // Lista fresca: reiniciar registro de canales rotos
                    val nuevo = lista.indexOfFirst { it.nombre == nombre }
                    if (nuevo < 0) {
                        // El canal que veias ya no esta en la lista
                        indice = indice.coerceIn(0, lista.size - 1)
                        ponerCanal(indice, true)
                    } else {
                        indice = nuevo
                        refrescarLista()
                        if (lista[nuevo].url != urlAnterior) {
                            aviso("Canal actualizado")
                            cancelarPrecarga()
                            reproducirEnActual(lista[nuevo].url)
                        } else {
                            cancelarPrecarga()
                            programarPrecarga()
                        }
                    }
                }
            }.start()
            main.postDelayed(this, segundosRevision * 1000)
        }
    }

    // ---------- Precarga del Siguiente Canal ----------

    private val precargarRunnable = Runnable { precargarProximoCanal() }
    private val refrescarPrecargaRunnable = Runnable {
        if (activo && indicePreload != -1 && (System.currentTimeMillis() - tiempoPrecarga >= 45_000)) {
            precargarProximoCanal()
        }
    }

    private fun programarPrecarga() {
        main.removeCallbacks(precargarRunnable)
        main.removeCallbacks(refrescarPrecargaRunnable)
        // En Android 9 TV / IPTV con límite de 1 conexión por usuario:
        // Desactivamos la precarga de un segundo reproductor en segundo plano, ya que
        // 1) Genera una 2ª conexión HTTP al proveedor IPTV que provoca bloqueo 403 Forbidden.
        // 2) Intenta inicializar un 2º decodificador de video por hardware, congelando la pantalla en Android 9 TV.
        return
    }

    private fun precargarProximoCanal() {
        if (!activo || canales.size < 2) return

        // Buscar el siguiente canal disponible, saltando los que ya sabemos que están rotos
        var offset = saltosDePrecargaFallida + 1
        var candidatoIndice = -1

        while (offset < canales.size) {
            val candidate = (indice + offset) % canales.size
            if (candidate != indice && !canalesRotos.contains(canales[candidate].url)) {
                candidatoIndice = candidate
                break
            }
            offset++
        }

        // Si todos los candidatos están en la lista de rotos o no hay ninguno
        if (candidatoIndice == -1 || candidatoIndice == indice) {
            cancelarPrecarga()
            return
        }

        saltosDePrecargaFallida = offset - 1

        // Si ya está precargando o listo para este canal, no reiniciar
        if (indicePreload == candidatoIndice && playerPreload != null) return

        val proximoCanal = canales[candidatoIndice]
        indicePreload = candidatoIndice
        preloadListo = false
        tiempoPrecarga = System.currentTimeMillis()

        // Resolver redirección o preparar MediaItem
        resolverUrlRedireccionAsync(proximoCanal.url) { urlFinal ->
            if (!activo || indicePreload != candidatoIndice) return@resolverUrlRedireccionAsync

            val p = playerPreload ?: crearPlayer(esPreload = true).also { playerPreload = it }
            configurarComoPreload(p)
            p.stop()
            p.clearMediaItems()
            p.playWhenReady = false
            p.setMediaItem(crearMediaItem(urlFinal, proximoCanal.url))
            p.prepare()

            // Cada 45s refresca la precarga para mantener el live edge fresco si no cambia de canal
            main.removeCallbacks(refrescarPrecargaRunnable)
            main.postDelayed(refrescarPrecargaRunnable, 45_000)
        }
    }

    private fun cancelarPrecarga() {
        main.removeCallbacks(precargarRunnable)
        main.removeCallbacks(refrescarPrecargaRunnable)
        indicePreload = -1
        preloadListo = false
        playerPreload?.stop()
        playerPreload?.clearMediaItems()
    }

    /**
     * Resuelve enlaces que no terminan en .m3u8 o que usan servicios de redirección (como jmp2.uk, stvp, FAST).
     * Sigue los códigos 301/302 para obtener la URL final del manifiesto y la almacena en caché.
     */
    private fun resolverUrlRedireccionAsync(urlOriginal: String, onResuelta: (String) -> Unit) {
        val enCache = urlResueltas[urlOriginal]
        if (enCache != null) {
            onResuelta(enCache)
            return
        }

        // Solo resolver previa si la URL proviene de servicios de redirección conocidos y
        // NO termina ya en .m3u8 (en ese caso ExoPlayer sigue el 301/302 por si solo).
        // Esto evita una peticion extra innecesaria al servidor IPTV.
        val lower = urlOriginal.lowercase()
        val requierePreResolucion =
            (lower.contains("jmp2.uk") || lower.contains("stvp")) && !lower.contains(".m3u8")

        if (!requierePreResolucion) {
            urlResueltas[urlOriginal] = urlOriginal
            onResuelta(urlOriginal)
            return
        }

        Thread {
            var finalUrl = urlOriginal
            try {
                var conn = URL(urlOriginal).openConnection() as HttpURLConnection
                conn.instanceFollowRedirects = false
                conn.connectTimeout = 4000
                conn.readTimeout = 4000
                conn.setRequestProperty("User-Agent", userAgent)
                conn.connect()

                var redirects = 0
                while (conn.responseCode in 300..399 && redirects < 5) {
                    val location = conn.getHeaderField("Location") ?: break
                    conn.disconnect()
                    finalUrl = location
                    conn = URL(finalUrl).openConnection() as HttpURLConnection
                    conn.instanceFollowRedirects = false
                    conn.connectTimeout = 4000
                    conn.readTimeout = 4000
                    conn.setRequestProperty("User-Agent", userAgent)
                    conn.connect()
                    redirects++
                }
                conn.disconnect()
            } catch (_: Exception) {
                // En caso de falla, fallback a la URL original
                finalUrl = urlOriginal
            }

            urlResueltas[urlOriginal] = finalUrl
            main.post { onResuelta(finalUrl) }
        }.start()
    }

    private fun crearMediaItem(urlFinal: String, urlOriginal: String = urlFinal): MediaItem {
        val builder = MediaItem.Builder().setUri(urlFinal)

        // Primero usamos el tipo que ya se descubrió para esta URL (por ejemplo, un enlace
        // sin extensión que resultó ser HLS). Si no, lo detectamos por la URL.
        val mimeCacheado = mimePorUrl[urlOriginal]
        val mime = mimeCacheado ?: FormatoMedia.detectarMime(urlFinal, urlOriginal)
        if (mime != null) builder.setMimeType(mime)

        return builder
            .setLiveConfiguration(
                MediaItem.LiveConfiguration.Builder()
                    // Nos mantenemos ~10 s detrás del directo: da colchón para redes inestables
                    // y permite que el buffer descargue varios segmentos por delante.
                    .setTargetOffsetMs(10_000)
                    .setMinOffsetMs(4_000)
                    .setMaxOffsetMs(30_000)
                    .setMinPlaybackSpeed(1f)
                    .setMaxPlaybackSpeed(1f) // velocidad fija: ahorra CPU/RAM del procesador de audio
                    .build()
            )
            .build()
    }

    // ---------- Cambiar de canal ----------

    private fun ponerCanal(i: Int, conBanner: Boolean) {
        if (canales.isEmpty()) return
        val pos = i.coerceIn(0, canales.size - 1)
        if (pos != indice) anterior = indice
        indice = pos
        val canal = canales[pos]
        getSharedPreferences("tv", MODE_PRIVATE).edit { putString("canal", canal.nombre) }
        if (conBanner) mostrarBanner("${pos + 1}   ${canal.nombre}")

        generacion++
        saltosDePrecargaFallida = 0
        intentosRecuperacion = 0
        canalArranco = false
        intentoHlsForzado = false
        main.removeCallbacks(reintentoDiferidoRunnable)
        detenerVigilanteCongelamiento()
        main.removeCallbacks(ejecutarRefrescoOkRunnable)
        main.removeCallbacks(precargarRunnable)
        main.removeCallbacks(refrescarPrecargaRunnable)

        // ¿El canal solicitado coincide con el canal precargado?
        if (pos == indicePreload && playerPreload != null) {
            // ¡INTERCAMBIO INSTANTÁNEO (Ping-Pong)!
            val viejo = playerActual
            playerActual = playerPreload
            playerPreload = viejo

            // El anterior se silencia y detiene para liberar RAM y red
            playerPreload?.let { configurarComoPreload(it) }
            playerPreload?.stop()
            playerPreload?.clearMediaItems()

            // El nuevo se activa en pantalla con audio
            playerActual?.let { configurarComoActual(it) }
            playerActual?.playWhenReady = true

            indicePreload = -1
            preloadListo = false

            if (playerActual?.playbackState == Player.STATE_READY) {
                videoListo = true
                canalArranco = true
                quitarSplash()
            }

            // Iniciar la precarga del siguiente en cola
            programarPrecarga()
        } else {
            // Cambio a un canal no precargado (ej. hacia atrás o salto numérico)
            cancelarPrecarga()
            reproducirEnActual(canal.url)
        }
    }

    private fun reproducirEnActual(link: String) {
        val gen = generacion
        resolverUrlRedireccionAsync(link) { urlFinal ->
            if (!activo || gen != generacion) return@resolverUrlRedireccionAsync

            val p = playerActual ?: crearPlayer(esPreload = false).also { playerActual = it }
            configurarComoActual(p)
            p.stop()
            p.clearMediaItems()
            p.setMediaItem(crearMediaItem(urlFinal, link))
            p.playWhenReady = true
            p.prepare()
        }
    }

    private fun cambiar(delta: Int) {
        reintentosLimite = 0
        if (canales.size < 2) {
            mostrarBanner("Solo hay un canal")
            return
        }

        // Si se cambia hacia adelante (+1) y hay un canal precargado listo,
        // sintonizar directamente ese canal precargado aunque se hayan saltado canales caídos intermedios
        if (delta == 1 && indicePreload != -1 && preloadListo) {
            ponerCanal(indicePreload, true)
            return
        }

        // En caso contrario, buscar el siguiente canal evitando los rotos si es posible
        var paso = delta
        var intentos = 0
        var destino = (indice + paso + canales.size) % canales.size

        while (canalesRotos.contains(canales[destino].url) && intentos < canales.size - 1) {
            paso += if (delta > 0) 1 else -1
            destino = (indice + paso + canales.size) % canales.size
            intentos++
        }

        ponerCanal(destino, true)
    }

    private val ocultarBanner = Runnable { banner.isVisible = false }

    private fun mostrarBanner(texto: String) {
        banner.text = texto
        banner.isVisible = true
        main.removeCallbacks(ocultarBanner)
        main.postDelayed(ocultarBanner, 4000)
    }

    // ---------- Numeros del control ----------

    private val irADigitos = Runnable {
        val n = digitos.toString().toIntOrNull()
        digitos.setLength(0)
        if (n != null && n in 1..canales.size) ponerCanal(n - 1, true)
        else mostrarBanner("Ese canal no existe")
    }

    private fun digito(d: Int) {
        if (digitos.length >= 3) digitos.setLength(0)
        digitos.append(d)
        mostrarBanner("Canal: $digitos")
        main.removeCallbacks(irADigitos)
        main.postDelayed(irADigitos, 1500)
    }

    // ---------- Panel de la lista ----------

    private val ocultarListaRunnable = Runnable { ocultarLista() }

    private fun refrescarLista() {
        adaptador.clear()
        adaptador.addAll(canales.mapIndexed { i, c ->
            (if (i == indice) "> " else "   ") + "${i + 1}   ${c.nombre}"
        })
        adaptador.notifyDataSetChanged()
    }

    private fun mostrarLista() {
        if (canales.isEmpty()) return
        refrescarLista()
        panel.isVisible = true
        listaView.requestFocus()
        listaView.post { listaView.setSelection(indice) }
        reiniciarAutoocultar()
    }

    private fun ocultarLista() {
        main.removeCallbacks(ocultarListaRunnable)
        panel.isVisible = false
    }

    private fun reiniciarAutoocultar() {
        main.removeCallbacks(ocultarListaRunnable)
        main.postDelayed(ocultarListaRunnable, 15000)
    }

    // ---------- Control remoto ----------

    override fun dispatchKeyEvent(event: KeyEvent?): Boolean {
        if (panel.isVisible && event?.action == KeyEvent.ACTION_DOWN) {
            reiniciarAutoocultar()
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (panel.isVisible) {
            if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_MENU) {
                ocultarLista()
                return true
            }
            return super.onKeyDown(keyCode, event)
        }
        when (keyCode) {
            KeyEvent.KEYCODE_CHANNEL_UP,
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_PAGE_UP -> { cambiar(+1); return true }

            KeyEvent.KEYCODE_CHANNEL_DOWN,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_PAGE_DOWN -> { cambiar(-1); return true }

            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_LAST_CHANNEL -> {
                if (anterior in canales.indices) ponerCanal(anterior, true)
                return true
            }

            // Flecha derecha: recarga silenciosa del canal
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                recargarCanalSilencioso()
                return true
            }

            // Botón Reproducir/Pausa o Botón Rojo/Verde del control remoto: Refresco silencioso
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_MEDIA_PLAY,
            KeyEvent.KEYCODE_PROG_RED,
            KeyEvent.KEYCODE_PROG_GREEN -> {
                recargarCanalSilencioso()
                return true
            }

            // 1 clic en OK refresca el canal (invisible)
            // Doble clic rápido en OK (dentro de 350ms) abre la lista de canales
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER -> {
                val ahora = System.currentTimeMillis()
                if (ahora - ultimoClickOk < 350) {
                    // Doble clic detectado: cancelar el refresco pendiente y abrir la lista
                    main.removeCallbacks(ejecutarRefrescoOkRunnable)
                    ultimoClickOk = 0L
                    mostrarLista()
                } else {
                    // Primer clic: programa la recarga invisible en 300ms por si viene un segundo clic
                    ultimoClickOk = ahora
                    main.removeCallbacks(ejecutarRefrescoOkRunnable)
                    main.postDelayed(ejecutarRefrescoOkRunnable, 300)
                }
                return true
            }

            KeyEvent.KEYCODE_MENU,
            KeyEvent.KEYCODE_GUIDE -> {
                mostrarLista()
                return true
            }

            KeyEvent.KEYCODE_INFO -> {
                canales.getOrNull(indice)?.let {
                    mostrarBanner("${indice + 1}   ${it.nombre}")
                }
                return true
            }

            in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> {
                digito(keyCode - KeyEvent.KEYCODE_0)
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }
}