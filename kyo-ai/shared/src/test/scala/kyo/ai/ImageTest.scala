package kyo.ai

import kyo.*

class ImageTest extends kyo.test.Test[Any]:

    "base64 round-trips through fromBase64/base64" in {
        val enc = Base64.encode(Span.from(Array[Byte](1, 2, 3)))
        assert(Image.fromBase64(enc).base64 == enc)
        assert(Image.fromBytes(Span.from(Array[Byte](1, 2, 3))).base64 == enc)
    }

    "equal bytes compare equal (CanEqual)" in {
        val a = Image.fromBase64("AAAA")
        val b = Image.fromBase64("AAAA")
        assert(a == b)
    }

    "Image Schema round-trips its base64 payload" in {
        val img = Image.fromBase64("SGVsbG8=")
        Json.decode[Image](Json.encode(img)) match
            case Result.Success(decoded) => assert(decoded == img, s"round-trip mismatch: $decoded")
            case other                   => assert(false, s"Image decode failed: $other")
    }

    private def bytes(ints: Int*): Span[Byte]            = Span.from(ints.map(_.toByte).toArray)
    private def ascii(s: String, rest: Int*): Span[Byte] = Span.from(s.getBytes("US-ASCII") ++ rest.map(_.toByte))

    "the media type is read off the leading bytes: PNG, GIF and WebP; anything else is image/jpeg" in {
        val png   = bytes(0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0, 0, 0, 13, 0x49, 0x48)
        val gif7  = ascii("GIF87a", 1, 0, 1, 0)
        val gif9  = ascii("GIF89a", 1, 0, 1, 0)
        val webp  = ascii("RIFF", 0x24, 0, 0, 0).concat(ascii("WEBPVP8 "))
        val jpg   = bytes(0xff, 0xd8, 0xff, 0xe0, 0, 0x10)
        val riff  = ascii("RIFF", 0x24, 0, 0, 0).concat(ascii("WAVEfmt "))
        val cases = List(
            png               -> "image/png",
            gif7              -> "image/gif",
            gif9              -> "image/gif",
            webp              -> "image/webp",
            jpg               -> "image/jpeg",
            riff              -> "image/jpeg",
            bytes(0x89, 0x50) -> "image/jpeg",
            Span.empty[Byte]  -> "image/jpeg"
        )
        cases.foreach { (raw, expected) =>
            assert(Image.fromBytes(raw).mediaType == expected, s"fromBytes $raw")
            assert(Image.fromBase64(Base64.encode(raw)).mediaType == expected, s"fromBase64 $raw")
            assert(Image.mediaTypeOf(Base64.encode(raw)) == expected, s"mediaTypeOf $raw")
        }
        assert(Image.fromBase64("not base64 at all!").mediaType == "image/jpeg", "an undecodable prefix is the default")
        succeed
    }

    "a stated media type is kept, whatever the bytes" in {
        val png = bytes(0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
        assert(Image.fromBytes(png, "image/x-custom").mediaType == "image/x-custom")
        assert(Image.fromBase64(Base64.encode(png), "image/jpeg").mediaType == "image/jpeg")
        assert(Image.fromBase64("AAAA", "image/png") != Image.fromBase64("AAAA"), "the type is part of the image")
    }

end ImageTest
