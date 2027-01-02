package com.bobobei.capture

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import com.google.zxing.*
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter

object InviteQr {
    fun valid(code:String) = Regex("NET/[A-Za-z0-9_-]{22}").matches(code)
    fun render(code:String):Bitmap {
        val size=660
        val bits=QRCodeWriter().encode(code,BarcodeFormat.QR_CODE,size,size,
            mapOf(EncodeHintType.ERROR_CORRECTION to "M"))
        val pixels=IntArray(size*size) { if(bits[it%size,it/size]) android.graphics.Color.BLACK else android.graphics.Color.WHITE }
        return Bitmap.createBitmap(pixels,size,size,Bitmap.Config.ARGB_8888)
    }
    fun read(resolver:ContentResolver,uri:Uri):String {
        val image=ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver,uri)) { decoder,info,_ ->
            decoder.allocator=ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetSampleSize(((maxOf(info.size.width,info.size.height)+2047)/2048).coerceAtLeast(1))
        }
        val w=image.width
        val h=image.height
        val pixels=IntArray(w*h)
        image.getPixels(pixels,0,w,0,0,w,h)
        image.recycle()
        val data=BinaryBitmap(HybridBinarizer(RGBLuminanceSource(w,h,pixels)))
        return QRCodeReader().decode(data,mapOf(DecodeHintType.TRY_HARDER to true)).text
    }
}
