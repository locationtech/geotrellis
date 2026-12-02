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

import java.nio.ByteOrder

/** Reads segments stored with FillOrder = 2 (least significant bit first): reverses the bits of every raw,
  * still-compressed byte before handing the segment to `underlying`. libtiff does the same for every codec
  * except JPEG, see TIFFReverseBits in TIFFFillStrip / TIFFFillTile:
  * https://gitlab.com/libtiff/libtiff/-/blob/master/libtiff/tif_read.c
  */
case class BitReversedDecompressor(underlying: Decompressor) extends Decompressor {
  def code: Int = underlying.code
  override def predictorCode: Int = underlying.predictorCode
  override def byteOrder: ByteOrder = underlying.byteOrder
  override def reversesBits: Boolean = true

  def decompress(bytes: Array[Byte], segmentIndex: Int): Array[Byte] =
    underlying.decompress(BitReversedDecompressor.reverseBits(bytes), segmentIndex)
}

object BitReversedDecompressor {
  private val reversed: Array[Byte] = Array.tabulate(256)(i => (Integer.reverse(i) >>> 24).toByte)

  def reverseBits(bytes: Array[Byte]): Array[Byte] = {
    val result = new Array[Byte](bytes.length)
    var i = 0
    while (i < bytes.length) {
      result(i) = reversed(bytes(i) & 0xff)
      i += 1
    }
    result
  }
}
