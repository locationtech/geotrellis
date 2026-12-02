/*
 * Copyright 2016 Azavea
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
import java.nio.ByteOrder

/** Widens unsigned samples of odd widths (stored as an MSB-first bit stream, as TIFF stores every width)
  * into big-endian samples of their native storage size. Every row of `rowSamples` samples
  * is padded to a whole byte, as TIFF requires; the padding bits are dropped.
  */
case class UnsignedOddBitsDecompressor(
  underlying: Decompressor,
  segmentSizes: Array[Int],
  rowSamples: Int,
  bitsPerSample: Int,
  bytesPerSample: Int,
  sourceByteOrder: ByteOrder
) extends Decompressor {
  def code: Int = underlying.code

  private val rowBytes = ((rowSamples.toLong * bitsPerSample + 7) / 8).toInt

  def decompress(bytes: Array[Byte], segmentIndex: Int): Array[Byte] = {
    val packed = underlying.decompress(bytes, segmentIndex)
    if (packed.length != segmentSizes(segmentIndex) || packed.length % rowBytes != 0)
      throw new MalformedGeoTiffException(s"Invalid packed TIFF segment $segmentIndex length")

    val rowCount = packed.length / rowBytes
    val result = new Array[Byte](Math.multiplyExact(Math.multiplyExact(rowCount, rowSamples), bytesPerSample))
    val mask = (1L << bitsPerSample) - 1
    var accumulator = 0L
    var bits = 0
    var input = 0
    var output = 0
    var sample = 0
    while (output < result.length) {
      while (bits < bitsPerSample) {
        accumulator = (accumulator << 8) | (packed(input) & 0xffL)
        input += 1
        bits += 8
      }
      bits -= bitsPerSample
      val unpacked = (accumulator >>> bits) & mask
      // libtiff swaps 24-bit samples according to the TIFF byte order; GDAL
      // compensates for that when packing, unlike for other nonstandard widths.
      val value =
        if (bitsPerSample == 24 && sourceByteOrder == ByteOrder.BIG_ENDIAN)
          ((unpacked & 0xffL) << 16) | (unpacked & 0xff00L) | (unpacked >>> 16)
        else unpacked
      var byte = bytesPerSample - 1
      while (byte >= 0) {
        result(output + byte) = (value >>> (8 * (bytesPerSample - 1 - byte))).toByte
        byte -= 1
      }
      output += bytesPerSample
      sample += 1
      // every row starts on a byte boundary: drop the remaining padding bits of the row.
      // tile rows never have padding (TileWidth is a multiple of 16); only strip rows do.
      if (sample == rowSamples) { sample = 0; bits = 0 }
    }
    result
  }
}
