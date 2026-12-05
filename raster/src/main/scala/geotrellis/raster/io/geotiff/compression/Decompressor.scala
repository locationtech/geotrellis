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

import geotrellis.raster.io.geotiff.tags.*
import geotrellis.raster.io.geotiff.tags.codes.SampleFormat
import geotrellis.raster.io.geotiff.reader.{GeoTiffReaderLimitationException, MalformedGeoTiffException}
import java.nio.ByteOrder
import spire.syntax.cfor.*

trait Decompressor extends Serializable {
  def code: Int
  def predictorCode: Int = Predictor.PREDICTOR_NONE

  def byteOrder: ByteOrder = ByteOrder.BIG_ENDIAN

  def decompress(bytes: Array[Byte], segmentIndex: Int): Array[Byte]

  /** Internally, we use the ByteBuffer's default byte ordering (BigEndian).
    * If the decompressed bytes are LittleEndian, flip 'em.
    */
  def flipEndian(bytesPerFlip: Int): Decompressor =
    new Decompressor {
      def code: Int = Decompressor.this.code
      override def predictorCode: Int = Decompressor.this.predictorCode
      override def reversesBits: Boolean = Decompressor.this.reversesBits

      override
      def byteOrder: ByteOrder = ByteOrder.LITTLE_ENDIAN // Since we have to flip, image data is in Little Endian

      def decompress(bytes: Array[Byte], segmentIndex: Int): Array[Byte] =
        flip(Decompressor.this.decompress(bytes, segmentIndex))

      def flip(bytes: Array[Byte]): Array[Byte] = {
        val arr = bytes.clone
        val size = arr.length

        var i = 0
        while (i < size) {
          var j = 0
          while (j < bytesPerFlip) {
            arr(i + j) = bytes(i + bytesPerFlip - 1 - j)
            j += 1
          }

          i += bytesPerFlip
        }

        arr
      }
    }

  def withPredictorDecoding(predictor: Predictor): Decompressor =
    new Decompressor {
      def code: Int = Decompressor.this.code
      override def predictorCode: Int = predictor.code
      override def byteOrder: ByteOrder = Decompressor.this.byteOrder
      override def reversesBits: Boolean = Decompressor.this.reversesBits

      def decompress(bytes: Array[Byte], segmentIndex: Int): Array[Byte] =
        predictor.decode(Decompressor.this.decompress(bytes, segmentIndex), segmentIndex)
    }

  /** True when the raw segments are stored with FillOrder = 2 */
  def reversesBits: Boolean = false

  def withBitReversal: Decompressor = BitReversedDecompressor(this)

  def withFillOrder(tiffTags: TiffTags): Decompressor =
    if (tiffTags.fillOrder == 2) withBitReversal else this
}

object Decompressor {
  def apply(tiffTags: TiffTags, byteOrder: ByteOrder): Decompressor = {
    import geotrellis.raster.io.geotiff.tags.codes.CompressionType.*

    def checkEndian(d: Decompressor): Decompressor =
      if(byteOrder != ByteOrder.BIG_ENDIAN && tiffTags.bitsPerPixel() > 8) {
        d.flipEndian(tiffTags.bytesPerPixel / tiffTags.bandCount)
      } else {
        d
      }

    def checkPredictor(d: Decompressor): Decompressor = {
      val predictor = Predictor(tiffTags)
      if(predictor.checkEndian)
        checkEndian(d).withPredictorDecoding(predictor)
      else
        d.withPredictorDecoding(predictor)
    }

    val bits = tiffTags.bitsPerSample
    val hasOddBitsPerSample = tiffTags.hasOddBitsPerSample
    val hasHalfFloatSamples = tiffTags.hasHalfFloatSamples

    // GDAL also opens signed packed samples, but reads them as unsigned; reject them instead:
    // https://github.com/OSGeo/gdal/blob/92efe385040845f5cea42b4222a165ee959732a1/frmts/gtiff/gtiffoddbitsband.cpp#L26-L48
    if (hasOddBitsPerSample && tiffTags.sampleFormat != SampleFormat.UnsignedInt)
      throw new GeoTiffReaderLimitationException(s"Only unsigned $bits-bit samples are supported")

    if (hasOddBitsPerSample && tiffTags.hasNotSupportedOddBitsLayout)
      throw new GeoTiffReaderLimitationException(s"Unsupported $bits-bit TIFF layout or predictor")

    val segmentCount = tiffTags.segmentCount
    val segmentSizes = Array.ofDim[Int](segmentCount)
    val bandCount = tiffTags.bandCount
    if (hasOddBitsPerSample) {
      // Odd-width rows are padded to a whole byte, which imageSegmentByteSize does not account for.
      val rowBytes = tiffTags.segmentRowBytes
      cfor(0)(_ < segmentCount, _ + 1) { i =>
        segmentSizes(i) = tiffTags.rowsInSegment(i) * rowBytes
      }
    } else if(!tiffTags.hasPixelInterleave || bandCount == 1) {
      cfor(0)(_ < segmentCount, _ + 1) { i =>
        segmentSizes(i) = tiffTags.imageSegmentByteSize(i).toInt
      }
    } else {
      cfor(0)(_ < segmentCount, _ + 1) { i =>
        segmentSizes(i) = tiffTags.imageSegmentByteSize(i).toInt * tiffTags.bandCount
      }
    }

    // Odd widths are unpacked from the raw bit stream (no byte order or predictor applies to them);
    // Float16 is widened to Float32 after the byte order and the predictor are undone on its 2-byte samples.
    def withSampleWidening(decompressor: Decompressor)(byteAlignedTransform: Decompressor => Decompressor): Decompressor =
      if (hasOddBitsPerSample)
        UnsignedOddBitsDecompressor(
          decompressor,
          segmentSizes,
          tiffTags.segmentRowSamples,
          bits,
          tiffTags.bandType.bytesPerSample,
          byteOrder
        )
      else if (hasHalfFloatSamples)
        HalfFloatDecompressor(byteAlignedTransform(decompressor))
      else
        byteAlignedTransform(decompressor)

    tiffTags.compression match {
      case Uncompressed =>
        withSampleWidening(NoCompressor.withFillOrder(tiffTags))(checkEndian)
      case LZWCoded =>
        withSampleWidening(
          LZWDecompressor
            .createDecompressor(segmentSizes, validateSegmentLength = hasOddBitsPerSample)
            .withFillOrder(tiffTags)
        )(checkPredictor)
      case ZLibCoded | PkZipCoded =>
        withSampleWidening(
          DeflateCompression
            .createDecompressor(segmentSizes, validateSegmentLength = hasOddBitsPerSample)
            .withFillOrder(tiffTags)
        )(checkPredictor)
      case PackBitsCoded =>
        withSampleWidening(
          PackBitsDecompressor
            .createDecompressor(segmentSizes, validateSegmentLength = hasOddBitsPerSample)
            .withFillOrder(tiffTags)
        )(checkEndian)
      case JpegCoded if hasOddBitsPerSample || hasHalfFloatSamples =>
        val msg = s"compression type JPEG is not supported for $bits-bit samples by this reader."
        throw new GeoTiffReaderLimitationException(msg)
      case JpegCoded =>
        checkEndian(JpegDecompressor(tiffTags)) // never bit-reversed, as in libtiff (TIFF_NOBITREV)
      case ZStdCoded =>
        withSampleWidening(ZStdCompression.createDecompressor.withFillOrder(tiffTags))(checkPredictor)

      // Unsupported compression types
      case HuffmanCoded =>
        val msg = "compression type CCITTRLE is not supported by this reader."
        throw new GeoTiffReaderLimitationException(msg)
      case GroupThreeCoded =>
        val msg = s"compression type CCITTFAX3 is not supported by this reader."
        throw new GeoTiffReaderLimitationException(msg)
      case GroupFourCoded =>
        val msg = s"compression type CCITTFAX4 is not supported by this reader."
        throw new GeoTiffReaderLimitationException(msg)
      case JpegOldCoded =>
        val msg = "old jpeg (compression = 6) is deprecated."
        throw new MalformedGeoTiffException(msg)
      case compression =>
        val msg = s"compression type $compression is not supported by this reader."
        throw new GeoTiffReaderLimitationException(msg)
    }
  }
}
