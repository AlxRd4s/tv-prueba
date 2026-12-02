@file:Suppress("PackageName", "PackageNaming")

package com.FajardoTV

import android.content.Context
import android.os.Handler
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.CryptoConfig
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.decoder.SimpleDecoder
import androidx.media3.decoder.SimpleDecoderOutputBuffer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DecoderAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import javazoom.jl.decoder.Bitstream
import javazoom.jl.decoder.Decoder
import javazoom.jl.decoder.SampleBuffer
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Soporte de audio MPEG-1/2 (MP2) y MP3 para Android TV.
 *
 * Por que existe este archivo:
 * 1) Muchas Android TV traen un decodificador MediaCodec de MP3 que se anuncia como compatible
 *    con "audio/mpeg-L2" pero en la practica solo decodifica Layer III. El reproductor lo elige,
 *    falla al decodificar y tumba TODO el canal (ni video ni audio). Por eso filtramos los MIME
 *    MPEG del selector de MediaCodec: asi el audio MP2/MP3 va al decodificador FFmpeg incluido
 *    en la app (o a JLayer como ultimo respaldo), que si entiende Layer I/II/III.
 * 2) Si FFmpeg no estuviera disponible en el dispositivo, JLayer (Java puro, sin NDK) sigue
 *    funcionando como respaldo para MP2/MP3.
 *
 * Dependencias necesarias en build.gradle del modulo app:
 *   implementation("com.googlecode.soundlibs:jlayer:1.0.1.4")
 *   implementation("org.jellyfin.media3:media3-ffmpeg-decoder:1.3.1+2")
 */

/** Crea el player con todos los renderers normales + el de MP2 al final. */
@UnstableApi
class FabricaRenderers(context: Context) : DefaultRenderersFactory(context) {

    init {
        Log.i(
            "FajardoTV",
            "FFmpeg disponible=${androidx.media3.decoder.ffmpeg.FfmpegLibrary.isAvailable()} " +
                    "MP2=${androidx.media3.decoder.ffmpeg.FfmpegLibrary.supportsFormat(MimeTypes.AUDIO_MPEG_L2)}"
        )
    }

    override fun buildAudioRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        audioSink: AudioSink,
        eventHandler: Handler,
        eventListener: AudioRendererEventListener,
        out: ArrayList<Renderer>
    ) {
        // MediaCodec no es fiable con MPEG audio (Layer II) ni con AC3/E-AC3/DTS/TrueHD
        // (muchos equipos anuncian soporte pero fallan al decodificar o no tienen passthrough).
        // Dejamos que esos formatos los resuelva FFmpeg; el resto sigue por hardware.
        val selectorSinAudioProblematico = MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
            if (debeUsarSoftware(mimeType)) {
                emptyList<MediaCodecInfo>()
            } else {
                mediaCodecSelector.getDecoderInfos(
                    mimeType,
                    requiresSecureDecoder,
                    requiresTunnelingDecoder
                )
            }
        }

        super.buildAudioRenderers(
            context,
            extensionRendererMode,
            selectorSinAudioProblematico,
            enableDecoderFallback,
            audioSink,
            eventHandler,
            eventListener,
            out
        )

        // Ultimo respaldo: decodificador Java puro. Solo se elige si FFmpeg no esta disponible.
        out.add(Mp2AudioRenderer(eventHandler, eventListener, audioSink))
    }

    private companion object {
        fun debeUsarSoftware(mimeType: String?): Boolean {
            // MPEG audio siempre va por FFmpeg/JLayer: MediaCodec suele decodificar mal Layer II.
            if (mimeType == MimeTypes.AUDIO_MPEG ||
                mimeType == MimeTypes.AUDIO_MPEG_L1 ||
                mimeType == MimeTypes.AUDIO_MPEG_L2
            ) return true

            // AC3/E-AC3/DTS/TrueHD solo se desvian si FFmpeg puede decodificarlos de verdad.
            // Si no, dejamos que MediaCodec/passthrough del equipo lo intente.
            if (mimeType == MimeTypes.AUDIO_AC3 ||
                mimeType == MimeTypes.AUDIO_E_AC3 ||
                mimeType == MimeTypes.AUDIO_E_AC3_JOC ||
                mimeType == MimeTypes.AUDIO_DTS ||
                mimeType == MimeTypes.AUDIO_DTS_HD ||
                mimeType == MimeTypes.AUDIO_TRUEHD
            ) {
                return androidx.media3.decoder.ffmpeg.FfmpegLibrary.isAvailable() &&
                        androidx.media3.decoder.ffmpeg.FfmpegLibrary.supportsFormat(mimeType)
            }

            return false
        }
    }
}

@UnstableApi
class Mp2AudioRenderer(
    eventHandler: Handler?,
    eventListener: AudioRendererEventListener?,
    audioSink: AudioSink
) : DecoderAudioRenderer<Mp2Decoder>(eventHandler, eventListener, audioSink) {

    override fun getName(): String = "Mp2AudioRenderer"

    override fun supportsFormatInternal(format: Format): Int {
        val mime = format.sampleMimeType
        return if (mime == MimeTypes.AUDIO_MPEG_L2 ||
            mime == MimeTypes.AUDIO_MPEG_L1 ||
            mime == MimeTypes.AUDIO_MPEG
        ) {
            RendererCapabilities.create(C.FORMAT_HANDLED)
        } else {
            RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
        }
    }

    override fun createDecoder(format: Format, cryptoConfig: CryptoConfig?): Mp2Decoder {
        Log.i("FajardoTV", "Usando Mp2AudioRenderer/JLayer para ${format.sampleMimeType}")
        return Mp2Decoder(format)
    }

    override fun getOutputFormat(decoder: Mp2Decoder): Format =
        Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_RAW)
            .setChannelCount(decoder.channelCount)
            .setSampleRate(decoder.sampleRate)
            .setPcmEncoding(C.ENCODING_PCM_16BIT)
            .build()
}

/**
 * Decodifica MP2/MP3 con JLayer. Cada bloque que entrega el extractor (normalmente un PES de TS)
 * puede contener uno o varios frames MPEG. Se decodifican todos y se entregan como un solo buffer
 * PCM con el timestamp del bloque.
 *
 * Se reutilizan Bitstream y Decoder entre bloques: los PES de audio de un TS son un flujo MPEG
 * continuo, y el BufferedInputStream interno de JLayer conserva los bytes del frame que queda
 * partido entre un PES y el siguiente. Asi no se pierde audio en cada frontera de paquete.
 * Solo se recrea todo si aparece un frame corrupto.
 */
@Suppress("UNCHECKED_CAST")
@UnstableApi
class Mp2Decoder(formato: Format) :
    SimpleDecoder<DecoderInputBuffer, SimpleDecoderOutputBuffer, androidx.media3.decoder.DecoderException>(
        arrayOfNulls<DecoderInputBuffer>(NUM_BUFFERS) as Array<DecoderInputBuffer>,
        arrayOfNulls<SimpleDecoderOutputBuffer>(NUM_BUFFERS) as Array<SimpleDecoderOutputBuffer>
    ) {

    private class FuenteBytes : InputStream() {
        private var datos = ByteArray(2048)
        private var pos = 0
        private var lim = 0

        fun cargar(origen: ByteBuffer) {
            val n = origen.remaining()
            if (datos.size < n) datos = ByteArray(n)
            origen.get(datos, 0, n)
            pos = 0
            lim = n
        }

        fun vaciar() {
            pos = 0
            lim = 0
        }

        override fun read(): Int = if (pos < lim) datos[pos++].toInt() and 0xFF else -1

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (pos >= lim) return -1
            val n = minOf(len, lim - pos)
            System.arraycopy(datos, pos, b, off, n)
            pos += n
            return n
        }

        override fun available(): Int = lim - pos
    }

    private val fuente = FuenteBytes()
    private var bitstream = Bitstream(fuente)
    private var decodificador = Decoder()

    // MP2 son 1152 muestras por frame: 2304 shorts (4608 bytes) en estereo. Espacio para varios frames.
    private var pcm = ByteArray(4608 * 8)

    @Volatile
    var sampleRate: Int = if (formato.sampleRate > 0) formato.sampleRate else 48000
        private set

    @Volatile
    var channelCount: Int = if (formato.channelCount > 0) formato.channelCount else 2
        private set

    init {
        setInitialInputBufferSize(4096)
    }

    override fun getName(): String = "Mp2DecoderJLayer"

    override fun createInputBuffer(): DecoderInputBuffer =
        DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)

    override fun createOutputBuffer(): SimpleDecoderOutputBuffer =
        SimpleDecoderOutputBuffer { salida -> releaseOutputBuffer(salida) }

    override fun createUnexpectedDecodeException(error: Throwable): androidx.media3.decoder.DecoderException =
        androidx.media3.decoder.DecoderException("Error inesperado decodificando MP2", error)

    /** Reinicio completo (flush/seek o frame corrupto). */
    private fun reiniciarTodo() {
        try {
            bitstream.close()
        } catch (_: Exception) {
        }
        fuente.vaciar()
        bitstream = Bitstream(fuente)
        decodificador = Decoder()
    }

    override fun decode(
        inputBuffer: DecoderInputBuffer,
        outputBuffer: SimpleDecoderOutputBuffer,
        reset: Boolean
    ): androidx.media3.decoder.DecoderException? {
        if (reset) reiniciarTodo()

        val entrada = inputBuffer.data
        if (entrada == null || !entrada.hasRemaining()) {
            outputBuffer.shouldBeSkipped = true
            return null
        }

        fuente.cargar(entrada)
        var total = 0

        try {
            while (true) {
                val cabecera = bitstream.readFrame() ?: break
                val salida = decodificador.decodeFrame(cabecera, bitstream) as SampleBuffer
                val shorts = salida.bufferLength
                val muestras = salida.buffer

                if (shorts > 0) {
                    val necesarios = total + shorts * 2
                    if (necesarios > pcm.size) pcm = pcm.copyOf(necesarios * 2)
                    for (i in 0 until shorts) {
                        val v = muestras[i].toInt()
                        pcm[total++] = v.toByte()          // little-endian (formato PCM de Android)
                        pcm[total++] = (v shr 8).toByte()
                    }
                    sampleRate = salida.sampleFrequency
                    channelCount = salida.channelCount
                }
                bitstream.closeFrame()
            }
        } catch (_: Exception) {
            // Frame corrupto: se descarta el resto del bloque y se resincroniza en el siguiente.
            // Importante: se recrean Bitstream Y Decoder juntos porque JLayer guarda una
            // referencia al Bitstream dentro del Decoder.
            reiniciarTodo()
        }

        if (total == 0) {
            outputBuffer.shouldBeSkipped = true
            return null
        }

        val destino = outputBuffer.init(inputBuffer.timeUs, total)
        destino.order(ByteOrder.nativeOrder())
        destino.put(pcm, 0, total)
        destino.flip()
        return null
    }

    override fun release() {
        super.release()
        try {
            bitstream.close()
        } catch (_: Exception) {
        }
    }

    private companion object {
        const val NUM_BUFFERS = 8
    }
}
