@file:Suppress("PackageName", "PackageNaming")

package com.FajardoTV

import androidx.media3.common.MimeTypes
import java.util.Locale

/**
 * Deteccion del tipo de contenido de una URL de IPTV.
 *
 * El problema tipico: muchas listas usan enlaces sin extension (.m3u8) o con extensiones
 * enganosas (.mp4 dentro de /live/ que en realidad es MPEG-TS). Si no se le dice a ExoPlayer
 * que tipo de manifiesto es, intenta leerlo como archivo progresivo y/o falla al arrancar.
 *
 * Aqui centralizamos esa deteccion para que MainActivity no tenga una cadena gigante de "if".
 */
internal object FormatoMedia {

    fun detectarMime(urlFinal: String, urlOriginal: String = urlFinal): String? {
        val final = urlFinal.lowercase(Locale.US)
        val original = urlOriginal.lowercase(Locale.US)

        // HLS: .m3u8 y tambien .m3u (muchos servidores Xtream entregan el manifiesto asi)
        if (final.contains(".m3u8") || final.contains(".m3u") ||
            original.contains(".m3u8") || original.contains(".m3u") ||
            final.contains("m3u8?") || original.contains("m3u8?") ||
            original.contains("jmp2.uk") || original.contains("stvp") ||
            original.contains("/sam-") || original.contains("/plu-") ||
            original.contains("/rok-") || final.contains("hls") || original.contains("hls")
        ) {
            return MimeTypes.APPLICATION_M3U8
        }

        // DASH
        if (final.contains(".mpd") || final.contains("/dash") || original.contains(".mpd")) {
            return MimeTypes.APPLICATION_MPD
        }

        // SmoothStreaming
        if (final.contains(".ism") || final.contains("manifest") && final.contains("smooth")) {
            return MimeTypes.APPLICATION_SS
        }

        // RTSP se detecta por el esquema de la URI, no por MIME.
        if (final.startsWith("rtsp://") || original.startsWith("rtsp://")) {
            return null
        }

        // Audio suelto. Va ANTES de /live/ porque las radios Xtream usan rutas como
        // /live/usuario/clave/123.mp3 y no deben tratarse como MPEG-TS.
        if (final.endsWith(".mp2") || final.endsWith(".mpa") || final.endsWith(".m2a") ||
            final.endsWith(".mp3") || final.contains("format=mp2")
        ) {
            return MimeTypes.AUDIO_MPEG
        }
        if (final.endsWith(".aac")) return MimeTypes.AUDIO_AAC
        if (final.endsWith(".m4a")) return MimeTypes.AUDIO_MP4
        if (final.endsWith(".ac3")) return MimeTypes.AUDIO_AC3
        if (final.endsWith(".eac3")) return MimeTypes.AUDIO_E_AC3
        if (final.endsWith(".flac")) return MimeTypes.AUDIO_FLAC
        if (final.endsWith(".opus")) return MimeTypes.AUDIO_OPUS

        // MPEG-TS: extension .ts, salida forzada o URLs Xtream del tipo /live/.../video.mp4
        if (final.endsWith(".ts") || final.contains("output=ts") ||
            final.contains("/live/") || original.contains("/live/")
        ) {
            return MimeTypes.VIDEO_MP2T
        }

        // Contenedores progresivos
        if (final.endsWith(".mp4") || final.endsWith(".m4v") || final.endsWith(".mov") ||
            final.contains(".mp4?") || final.contains("format=mp4")
        ) {
            return MimeTypes.VIDEO_MP4
        }
        if (final.endsWith(".mkv") || final.endsWith(".webm")) {
            return MimeTypes.VIDEO_WEBM
        }

        // Sin extension conocida: dejamos que los extractores detecten el contenido
        // (MPEG-TS se detecta por el byte de sincronizacion 0x47).
        return null
    }
}
