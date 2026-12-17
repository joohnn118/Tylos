package com.udm.common

import android.os.Bundle
import android.os.Parcel

object BundleParceling {
    fun marshall(bundle: Bundle): ByteArray {
        val parcel = Parcel.obtain()
        return try {
            parcel.writeBundle(bundle)
            parcel.marshall()
        } finally {
            parcel.recycle()
        }
    }

    fun unmarshall(
        bytes: ByteArray,
        classLoader: ClassLoader? = BundleParceling::class.java.classLoader
    ): Bundle? {
        if (bytes.isEmpty()) return null
        val parcel = Parcel.obtain()
        return try {
            parcel.unmarshall(bytes, 0, bytes.size)
            parcel.setDataPosition(0)
            parcel.readBundle(classLoader)
        } catch (_: Throwable) {
            null
        } finally {
            parcel.recycle()
        }
    }
}
