@file:Suppress("PackageName", "PackageNaming")

package com.FajardoTV

import android.content.Context
import android.os.Handler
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
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import javazoom.jl.decoder.Bitstream
import javazoom.jl.decoder.Decoder
import javazoom.jl.decoder.SampleBuffer
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Soporte de audio MPEG-1 Layer II (MP2) para Android TV.
 *
 * Por que existe: el MediaCodec de muchas Android TV no trae decodificador MP2 y la extension
 * FFmpeg de Media3 no se publica en Maven (y las versiones precompiladas no incluyen mp2).
 * Aqui el MP2 se decodifica con JLayer (Java puro, sin NDK), que es ligero para audio de
 * 64-192 kbps y no necesita compilar nada.
 *
 * Dependencia necesaria en build.gradle del modulo app:
 *   implementation("com.googlecode.soundlibs:jlayer:1.0.1.4") { exclude(group = "junit") }
 */

/** Crea el player con todos los renderers normales + el de MP2 al final. */
@UnstableApi
class FabricaRenderers(context: Context) : DefaultRenderersFactory(context) {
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
        super.buildAudioRenderers(
            context, extensionRendererMode, mediaCodecSelector,
            enableDecoderFallback, audioSink, eventHandler, eventListener, out
        )
        // Solo toma los flujos "audio/mpeg-L2"; todo lo demas sigue con MediaCodec.
        out.add(Mp2AudioRenderer(eventHandler, eventListener, audioSink))
    }
}

@UnstableApi
class Mp2AudioRenderer(
    eventHandler: Handler?,
    eventListener: AudioRendererEventListener?,
    audioSink: AudioSink
) : DecoderAudioRenderer<Mp2Decoder>(eventHandler, eventListener, audioSink) {

    override fun getName(): String = "Mp2AudioRenderer"

    override fun supportsFormatInternal(format: Format): Int =
        if (MimeTypes.AUDIO_MPEG_L2 == format.sampleMimeType) {
            RendererCapabilities.create(C.FORMAT_HANDLED)
        } else {
            RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
        }

    override fun createDecoder(format: Format, cryptoConfig: CryptoConfig?): Mp2Decoder =
        Mp2Decoder(format)

    override fun getOutputFormat(decoder: Mp2Decoder): Format =
        Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_RAW)
            .setChannelCount(decoder.channelCount)
            .setSampleRate(decoder.sampleRate)
            .setPcmEncoding(C.ENCODING_PCM_16BIT)
            .build()
}

/**
 * Cada muestra que llega del extractor TS es exactamente un frame MP2.
 * Se reutiliza un solo Bitstream/Decoder de JLayer para no generar basura por frame;
 * solo se recrean al hacer seek/flush o si llega un frame corrupto.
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
    private var pcm = ByteArray(4608 * 4)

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

    private fun reiniciarFlujo() {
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
        if (reset) reiniciarFlujo()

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

                if (total + shorts * 2 > pcm.size) pcm = pcm.copyOf((total + shorts * 2) * 2)
                for (i in 0 until shorts) {
                    val v = muestras[i].toInt()
                    pcm[total++] = v.toByte()          // little-endian (formato PCM de Android)
                    pcm[total++] = (v shr 8).toByte()
                }
                sampleRate = salida.sampleFrequency
                channelCount = salida.channelCount
                bitstream.closeFrame()
            }
        } catch (_: Exception) {
            // Frame corrupto: se descarta y se resincroniza en el siguiente (como hace MediaCodec).
            reiniciarFlujo()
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
        const val NUM_BUFFERS = 4
    }
}