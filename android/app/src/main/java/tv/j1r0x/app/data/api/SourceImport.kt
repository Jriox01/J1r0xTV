package tv.j1r0x.app.data.api

import android.graphics.BitmapFactory
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import kotlinx.serialization.json.*
import java.io.ByteArrayOutputStream
import java.io.InputStream

object SourceImport {
    fun parse(text: String): SourceConfiguration {
        require(text.length <= 4096)
        val fields = Json.parseToJsonElement(text).jsonObject
        require(fields.keys == setOf("version","name","base","auth"))
        require(fields["version"] == JsonPrimitive(1))
        fun value(key: String) = fields.getValue(key).jsonPrimitive.let {
            require(it.isString && it.content.none { c -> c.isISOControl() || c in '\u202a'..'\u202e' || c in '\u2066'..'\u2069' })
            it.content
        }
        val base = value("base")
        require(Regex("https://[A-Za-z0-9.-]+(:[0-9]{1,5})?(/[A-Za-z0-9_-]+)*/?").matches(base))
        val draft = SourceConfiguration(name = value("name"), base = base)
        draft.request("info")
        return draft.copy(auth = Auth.valueOf(value("auth")))
    }

    fun qr(width: Int, height: Int, pixels: IntArray): SourceConfiguration {
        val image = RGBLuminanceSource(width,height,pixels)
        return parse(QRCodeReader().decode(BinaryBitmap(HybridBinarizer(image))).text)
    }

    fun read(stream: InputStream, image: Boolean): SourceConfiguration {
        val limit = if (image) 2097152 else 4096
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (true) {
            val n = stream.read(buffer)
            if (n < 0) break
            require(output.size() + n <= limit)
            output.write(buffer,0,n)
        }
        val bytes = output.toByteArray()
        if (!image) return parse(bytes.decodeToString(throwOnInvalidSequence = true))
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes,0,bytes.size,size)
        require(size.outWidth in 1..2048 && size.outHeight in 1..2048)
        val bitmap = requireNotNull(BitmapFactory.decodeByteArray(bytes,0,bytes.size))
        try {
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels,0,bitmap.width,0,0,bitmap.width,bitmap.height)
            return qr(bitmap.width,bitmap.height,pixels)
        } finally { bitmap.recycle() }
    }
}
