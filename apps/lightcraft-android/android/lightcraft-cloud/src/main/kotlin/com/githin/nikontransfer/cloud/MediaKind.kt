package com.githin.nikontransfer.cloud

/** What a file is, from its name: how it is shown and previewed. */
enum class MediaKind {
    /** JPEG, PNG, WebP, HEIC…: decoded by the phone. */
    PHOTO,
    /** A camera RAW file: shown through its embedded JPEG. */
    RAW,
    /** A video the phone can play (MP4, MOV…). */
    VIDEO,
    /** A RAW video (Nikon N-RAW `.NEV`, ProRes RAW…): its embedded preview only. */
    RAW_VIDEO,
    AUDIO,
    OTHER;

    val isVisual: Boolean get() = this == PHOTO || this == RAW || this == VIDEO || this == RAW_VIDEO

    companion object {
        private val PHOTO_EXT = setOf("jpg", "jpeg", "jpe", "png", "webp", "gif", "heic", "heif", "avif", "bmp")
        // TIFF-based RAW formats keep a JPEG preview in their IFDs; CR3 and RAF in their own boxes
        private val RAW_EXT = setOf(
            "nef", "nrw", "dng", "cr2", "cr3", "arw", "srf", "sr2", "orf", "rw2", "raf", "pef", "srw", "3fr", "iiq", "erf", "kdc", "mos", "rwl", "x3f",
            "tif", "tiff",
        )
        private val VIDEO_EXT = setOf("mp4", "m4v", "mov", "3gp", "webm", "mkv")
        private val RAW_VIDEO_EXT = setOf("nev", "r3d", "braw", "crm")
        private val AUDIO_EXT = setOf("mp3", "m4a", "aac", "wav", "flac", "ogg", "opus")

        fun extension(name: String): String {
            val base = baseName(name)
            val dot = base.lastIndexOf('.')
            return if (dot <= 0 || dot == base.length - 1) "" else base.substring(dot + 1).lowercase()
        }

        fun of(name: String): MediaKind = when (extension(name)) {
            in PHOTO_EXT -> PHOTO
            in RAW_EXT -> RAW
            in VIDEO_EXT -> VIDEO
            in RAW_VIDEO_EXT -> RAW_VIDEO
            in AUDIO_EXT -> AUDIO
            else -> OTHER
        }

        /** A MIME type for sharing and players ("application/octet-stream" when unknown). */
        fun mime(name: String): String = when (val ext = extension(name)) {
            "jpg", "jpeg", "jpe" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "heic" -> "image/heic"
            "heif" -> "image/heif"
            "avif" -> "image/avif"
            "bmp" -> "image/bmp"
            "tif", "tiff" -> "image/tiff"
            "dng" -> "image/x-adobe-dng"
            "nef", "nrw" -> "image/x-nikon-nef"
            "cr2" -> "image/x-canon-cr2"
            "cr3" -> "image/x-canon-cr3"
            "arw" -> "image/x-sony-arw"
            "mp4", "m4v" -> "video/mp4"
            "mov" -> "video/quicktime"
            "3gp" -> "video/3gpp"
            "webm" -> "video/webm"
            "mkv" -> "video/x-matroska"
            "mp3" -> "audio/mpeg"
            "m4a", "aac" -> "audio/mp4"
            "wav" -> "audio/wav"
            "flac" -> "audio/flac"
            "ogg", "opus" -> "audio/ogg"
            "pdf" -> "application/pdf"
            "txt" -> "text/plain"
            else -> "application/octet-stream"
        }
    }
}

/** The last part of a stored path (originals are named by their full path on the computer). LightCraft's `drive::base_name`. */
fun baseName(path: String): String = path.split('/', '\\').lastOrNull { it.isNotEmpty() } ?: path

/** The folder part of a stored path ("" for none). LightCraft's `drive::dir_name`. */
fun dirName(path: String): String {
    val trimmed = path.trimEnd('/', '\\')
    val i = maxOf(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'))
    return when {
        i < 0 -> ""
        i == 0 -> trimmed.substring(0, 1)
        else -> trimmed.substring(0, i)
    }
}
