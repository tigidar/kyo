package kyo.ai

import kyo.*

/** A minimal base64 image carrier for multimodal LLM messages.
  *
  * `Image` is a thin carrier of an already-base64-encoded image payload for inclusion in a user message
  * sent to a vision-capable model. It is a transport carrier only: it does not decode, resize, or validate
  * the image. It carries the payload's media type (`image/jpeg`, `image/png`, `image/gif`, `image/webp`),
  * which every completion backend sends with the payload. Build one from an existing base64 string via
  * `Image.fromBase64`, or from raw bytes via `Image.fromBytes` (which encodes via the cross-platform
  * `kyo.Base64`); without a stated type, both read the type off the payload's leading bytes (the PNG, GIF
  * and WebP signatures), and anything else is `image/jpeg`. Two images compare equal when their base64
  * content and media type are equal (`derives CanEqual`).
  */
final case class Image private (base64: String, mediaType: String = Image.jpeg) derives CanEqual, Schema

object Image:

    /** The media type of a payload with no recognized signature. */
    val jpeg: String = "image/jpeg"

    /** Wraps an already-base64-encoded payload, its media type read off its leading bytes. */
    def fromBase64(encoded: String): Image = Image(encoded, mediaTypeOf(encoded))

    /** Wraps an already-base64-encoded payload of the stated media type. */
    def fromBase64(encoded: String, mediaType: String): Image = Image(encoded, mediaType)

    /** Builds an image from raw bytes, encoding via the cross-platform `kyo.Base64` (RFC 4648); the media type
      * is read off the leading bytes.
      */
    def fromBytes(bytes: Span[Byte]): Image = Image(Base64.encode(bytes), sniff(bytes).getOrElse(jpeg))

    /** Builds an image of the stated media type from raw bytes. */
    def fromBytes(bytes: Span[Byte], mediaType: String): Image = Image(Base64.encode(bytes), mediaType)

    /** The media type a base64 payload's leading bytes name, `image/jpeg` when none. Twelve bytes (sixteen
      * base64 characters) hold every signature read here.
      */
    def mediaTypeOf(encoded: String): String =
        Base64.decode(encoded.take(16)).toMaybe.flatMap(sniff).getOrElse(jpeg)

    private def sniff(bytes: Span[Byte]): Maybe[String] =
        def startsWith(offset: Int, signature: Seq[Int]): Boolean =
            bytes.size >= offset + signature.size &&
                signature.zipWithIndex.forall((b, i) => (bytes(offset + i) & 0xff) == b)
        def ascii(s: String): Seq[Int] = s.map(_.toInt)
        if startsWith(0, Seq(0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)) then Present("image/png")
        else if startsWith(0, ascii("GIF87a")) || startsWith(0, ascii("GIF89a")) then Present("image/gif")
        else if startsWith(0, ascii("RIFF")) && startsWith(8, ascii("WEBP")) then Present("image/webp")
        else Absent
        end if
    end sniff

end Image
