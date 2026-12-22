package com.goldbot
data class Candle(val t: Long, val o: Double, val h: Double, val l: Double, val c: Double, val v: Double = 0.0, val ct: Long = 0L)
