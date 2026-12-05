/*
 * Copyright 2026 Azavea
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package geotrellis.raster.io.geotiff.compression

import geotrellis.raster.io.geotiff.reader.MalformedGeoTiffException

/** Widens big-endian IEEE half-precision (Float16) samples into big-endian Float32 samples,
  * as GDAL reads them in GDAL < 3.11. `underlying` has already undone the byte order and the predictor.
  */
case class HalfFloatDecompressor(underlying: Decompressor) extends Decompressor {
  def code: Int = underlying.code

  def decompress(bytes: Array[Byte], segmentIndex: Int): Array[Byte] = {
    val half = underlying.decompress(bytes, segmentIndex)
    if (half.length % 2 != 0)
      throw new MalformedGeoTiffException(s"Invalid 16-bit floating point TIFF segment $segmentIndex length")

    val result = new Array[Byte](Math.multiplyExact(half.length, 2))
    var input = 0
    var output = 0
    while (input < half.length) {
      val bits = java.lang.Float.floatToRawIntBits(HalfFloatDecompressor.halfToFloat(((half(input) & 0xff) << 8) | (half(input + 1) & 0xff)))
      result(output) = (bits >>> 24).toByte
      result(output + 1) = (bits >>> 16).toByte
      result(output + 2) = (bits >>> 8).toByte
      result(output + 3) = bits.toByte
      input += 2
      output += 4
    }
    result
  }
}

object HalfFloatDecompressor {
  private final val SubnormalScale = 1.0f / (1 << 24) // 2^-24, the smallest Float16 subnormal

  /** Converts the 16 bits of an IEEE half-precision value; the same as `Float.float16ToFloat` (Java 20+). */
  def halfToFloat(half: Int): Float = {
    val sign = (half & 0x8000) << 16
    val exponent = (half >>> 10) & 0x1f
    val mantissa = half & 0x3ff
    exponent match {
      // ±Inf and NaN, keeping the NaN payload
      case 0x1f => java.lang.Float.intBitsToFloat(sign | 0x7f800000 | (mantissa << 13))
      // ±0 and subnormals: mantissa * 2^-24, exact in Float32
      case 0 =>
        val value = mantissa * SubnormalScale
        if (sign != 0) -value else value
      // normal values: rebias the exponent from 15 to 127
      case _ => java.lang.Float.intBitsToFloat(sign | ((exponent + 112) << 23) | (mantissa << 13))
    }
  }
}
