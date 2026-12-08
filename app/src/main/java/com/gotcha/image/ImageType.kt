package com.gotcha.image

/** An image format Gotcha saves or shares, with its MIME type and file extension. */
internal enum class ImageType(val mime: String, val extension: String) {
    PNG("image/png", "png"),
    JPEG("image/jpeg", "jpg"),
    WEBP("image/webp", "webp"),
    GIF("image/gif", "gif")
}

/** The format the bytes are in, read from their signature; JPEG when unrecognised. */
internal fun imageTypeOf(bytes: ByteArray): ImageType {
    fun at(offset: Int, vararg expected: Int) =
        bytes.size >= offset + expected.size &&
            expected.indices.all { bytes[offset + it].toInt() and 0xFF == expected[it] }
    return when {
        at(0, 0x89, 0x50, 0x4E, 0x47) -> ImageType.PNG
        at(0, 0xFF, 0xD8, 0xFF) -> ImageType.JPEG
        at(0, 0x52, 0x49, 0x46, 0x46) && at(8, 0x57, 0x45, 0x42, 0x50) -> ImageType.WEBP
        at(0, 0x47, 0x49, 0x46, 0x38) -> ImageType.GIF
        else -> ImageType.JPEG
    }
}

/** [name] with an extension for [type]: an image extension is replaced, anything else is kept. */
internal fun withExtension(name: String, type: ImageType): String {
    val ext = name.substringAfterLast('.', "").lowercase()
    val base = if (ext in IMAGE_EXTENSIONS) name.substringBeforeLast('.') else name
    return "$base.${type.extension}"
}

private val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp", "gif")
