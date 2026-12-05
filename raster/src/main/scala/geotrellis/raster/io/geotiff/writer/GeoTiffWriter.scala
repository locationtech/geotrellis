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

package geotrellis.raster.io.geotiff.writer

import geotrellis.raster.io.geotiff.*
import geotrellis.raster.io.geotiff.compression.{Compression, Decompressor, HalfFloatDecompressor, UnsignedOddBitsDecompressor}
import spire.syntax.cfor.*

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteOrder

object GeoTiffWriter {
  def write(geoTiff: GeoTiffData, path: String): Unit = write(geoTiff, path, optimizedOrder = false)

  def write(geoTiff: GeoTiffData, path: String, optimizedOrder: Boolean): Unit = {
    val fos = new FileOutputStream(new File(path))
    try {
      val dos = new DataOutputStream(fos)
      try {
        new GeoTiffWriter(geoTiff, dos).write(optimizedOrder)
      } finally {
        dos.close()
      }
    } finally {
      fos.close()
    }
  }

  def write(geoTiff: GeoTiffData): Array[Byte] = write(geoTiff, optimizedOrder = false)

  def write(geoTiff: GeoTiffData, optimizedOrder: Boolean): Array[Byte] = {
    val bos = new ByteArrayOutputStream()
    try {
      val dos = new DataOutputStream(bos)
      try {
        new GeoTiffWriter(geoTiff, dos).write(optimizedOrder)
        bos.toByteArray
      } finally {
        dos.close()
      }
    } finally {
      bos.close()
    }
  }

  private final case class RecompressedImageData(
    cols: Int,
    rows: Int,
    bandType: BandType,
    bandCount: Int,
    segmentLayout: GeoTiffSegmentLayout,
    segmentBytes: SegmentBytes,
    decompressor: Decompressor
  ) extends GeoTiffImageData

  private def requiresRecompression(decompressor: Decompressor): Boolean =
    decompressor.isInstanceOf[UnsignedOddBitsDecompressor] ||
      decompressor.isInstanceOf[HalfFloatDecompressor] ||
      decompressor.reversesBits

  /**
   * Recompresses the source GeoTiffData where necessary to normalize
   * sample widths and bit ordering.
   *
   * Non-standard sample widths are expanded to supported byte-aligned
   * representations (e.g., 12-bit samples are expanded to 16 bits),
   * Float16 samples are expanded to Float32, and reversed bit ordering is corrected.
   */
  private final case class RecompressedGeoTiffData(source: GeoTiffData) extends GeoTiffData {
    val cellType = source.cellType
    def extent = source.extent
    def crs = source.crs
    def tags = source.tags
    def options = source.options
    val overviews: List[GeoTiffData] = source.overviews.map(RecompressedGeoTiffData(_))
    val imageData: GeoTiffImageData =
      if (requiresRecompression(source.imageData.decompressor)) recompress(source.imageData, options.compression)
      else source.imageData
  }

  private def recompress(data: GeoTiffImageData, compression: Compression): GeoTiffImageData = {
    val count = data.segmentBytes.length
    val compressor = compression.createCompressor(count)
    val segments = Array.ofDim[Array[Byte]](count)
    data.segmentBytes.getSegments(0 until count).foreach { case (i, bytes) =>
      segments(i) = compressor.compress(data.decompressor.decompress(bytes, i), i)
    }
    RecompressedImageData(
      data.cols,
      data.rows,
      data.bandType,
      data.bandCount,
      data.segmentLayout,
      new ArraySegmentBytes(segments),
      compressor.createDecompressor()
    )
  }

  private def ifds(geoTiff: GeoTiffData): List[GeoTiffData] = geoTiff :: geoTiff.overviews
}

class GeoTiffWriter(source: GeoTiffData, dos: DataOutputStream) {
  private val geoTiff: GeoTiffData = GeoTiffWriter.RecompressedGeoTiffData(source)
  implicit val toBytes: ToBytes =
    if(geoTiff.imageData.decompressor.byteOrder == ByteOrder.BIG_ENDIAN) {
      BigEndianToBytes
    } else {
      LittleEndianToBytes
    }

  lazy val IFDs: List[GeoTiffData] = GeoTiffWriter.ifds(geoTiff)

  // Used to immediately write values to our ultimate destination.
  var index: Long = 0
  def writeByte(value: Byte): Unit = { dos.writeByte(value.toInt); index += 1 }
  def writeBytes(value: Array[Byte]): Unit =  { dos.write(value, 0, value.length); index += value.length }

  def writeShort(value: Int): Unit = { writeBytes(toBytes(value.toShort)) }
  def writeInt(value: Int): Unit = { writeBytes(toBytes(value)) }
  def writeLong(value: Long): Unit = { writeBytes(toBytes(value)) }
  def writeFloat(value: Float): Unit = { writeBytes(toBytes(value)) }
  def writeDouble(value: Double): Unit = { writeBytes(toBytes(value)) }

  private def append(list: List[GeoTiffData]): Unit = {
    val ifds = list.iterator
    ifds.foreach(append(_, !ifds.hasNext))
  }

  private def append(geoTiff: GeoTiffData, last: Boolean = true): Unit = {
    val isBigTiff = geoTiff.options.tiffType == BigTiff
    val offsetSize = if (isBigTiff) 8 else 4

    val (fieldValues, offsetFieldValueBuilder) = TiffTagFieldValue.collect(geoTiff)
    val segments = geoTiff.imageData.segmentBytes
    val segmentCount = segments.size
    val segmentBytesCount = (0 until segmentCount).map(segments.getSegmentByteCount).foldLeft(0L)(_ + _)

    // footprint of tags themselves
    val tagFieldSize = if (isBigTiff) 20 else 12
    val tagFieldByteCount = (fieldValues.length + 1) * tagFieldSize // + 1 for StripOffsets/TileOffsets tag

    // footprint of data behind a tag's offset (= doesn't fit in 4/8 bytes tag data)
    val tagDataByteCount = {
      var s = 0
      cfor(0)(_ < fieldValues.length, _ + 1) { i =>
        val len = fieldValues(i).value.length
        // If value fits, we store it in the offset,
        // so only count data larger than offset size.
        if (len > offsetSize) {
          s += fieldValues(i).value.length
        }
      }

      // Account for offsetFieldValue size
      if(segmentCount > 1) {
        s += (segmentCount * offsetSize)
      }

      s
    }

    // Write tag start offset (immediately after this 4 byte integer)
    // writeInt(index + 4)

    // Compute the offsetFieldValue
    val offsetFieldValue = { // StripOffsets/TileOffsets tag
      val numberOfTags = if (isBigTiff) 8 else 2

      val imageDataStartOffset = // image starts right after this IFD
        index +
          numberOfTags + // number of tags
          offsetSize + // next IFD address
          tagFieldByteCount + tagDataByteCount


      val offsets = Array.ofDim[Long](segmentCount)
      var offset = imageDataStartOffset
      segments.getSegments(0 until segmentCount).foreach { case (i, segment) =>
        offsets(i) = offset
        offset += segment.length
      }
      offsetFieldValueBuilder(offsets)
    }

    // Sort the fields by tag code.
    val sortedTagFieldValues = (offsetFieldValue :: fieldValues.toList).sortBy(_.tag).toArray

    // Write the number of tags
    if (isBigTiff) writeLong(sortedTagFieldValues.length)
    else writeShort(sortedTagFieldValues.length)

    // Write tag fields, sorted by tag code.
    val tagDataStartOffset = // offset of data behind a tag's offset (= doesn't fit in 4/8 bytes tag data)
      index +
        offsetSize + // next IFD address
        tagFieldByteCount

    var tagDataOffset = tagDataStartOffset

    cfor(0)(_ < sortedTagFieldValues.length, _ + 1) { i =>
      val TiffTagFieldValue(tag, fieldType, length, value) = sortedTagFieldValues(i)
      writeShort(tag)
      writeShort(fieldType)
      if (isBigTiff) writeLong(length) else writeInt(length.toInt)
      if(value.length > offsetSize) {
        if (isBigTiff) writeLong(tagDataOffset) else writeInt(tagDataOffset.toInt)
        tagDataOffset += value.length
      } else {
        var i = 0
        while(i < value.length) {
          writeByte(value(i))
          i += 1
        }
        while(i < offsetSize) {
          writeByte(0.toByte)
          i += 1
        }
      }
    }

    // Write 0 integer to indicate the end of the last IFD.
    if(last) {
      if (isBigTiff) writeLong(0) else writeInt(0)
    } else {
      if (isBigTiff) writeLong(tagDataOffset + segmentBytesCount) else writeInt((tagDataOffset + segmentBytesCount).toInt)
    }

    assert(index == tagDataStartOffset, s"Writer error: index at $index, should be $tagDataStartOffset")
    assert(tagDataOffset == tagDataStartOffset + tagDataByteCount)

    // write tag data
    cfor(0)(_ < sortedTagFieldValues.length, _ + 1) { i =>
      val TiffTagFieldValue(tag, fieldType, length, value) = sortedTagFieldValues(i)
      if(value.length > offsetSize) {
        writeBytes(value)
      }
    }

    // Write the image data.
    segments.getSegments(0 until segmentCount).foreach { case (_, segment) =>
      writeBytes(segment)
    }
  }

  private def appendCloudOptimized(list: List[GeoTiffData]): Unit = {
    val ifdCount = list.length

    val dataOffsets = list.map { geoTiff =>
      val isBigTiff = geoTiff.options.tiffType == BigTiff
      val offsetSize = if (isBigTiff) 8 else 4

      val (fieldValues, offsetFieldValueBuilder) = TiffTagFieldValue.collect(geoTiff)
      val segments = geoTiff.imageData.segmentBytes
      val segmentCount = segments.size
      val segmentBytesCount = (0 until segmentCount).map(segments.getSegmentByteCount).foldLeft(0L)(_ + _)

      val tagFieldSize = if (isBigTiff) 20 else 12
      val tagFieldByteCount = (fieldValues.length + 1) * tagFieldSize

      val tagDataByteCount = {
        var s = 0
        cfor(0)(_ < fieldValues.length, _ + 1) { i =>
          val len = fieldValues(i).value.length
          // If value fits, we store it in the offset,
          // so only count data more than offset size.
          if(len > offsetSize) {
            s += fieldValues(i).value.length
          }
        }

        // Account for offsetFieldValue size
        if(segmentCount > 1) {
          s += (segmentCount * offsetSize)
        }

        s
      }

      val imageDataStartOffset =
        (if (isBigTiff) 8L else 2L) + // number of tags
        offsetSize + // next IFD address
        tagFieldByteCount + tagDataByteCount

      (fieldValues -> offsetFieldValueBuilder, tagFieldByteCount -> tagDataByteCount, imageDataStartOffset -> segmentBytesCount)
    }


    // IFD image data is stored here, sorted from min to max
    val imageData = new Array[(SegmentBytes, Int)](ifdCount)
    
    cfor(0)(_ < ifdCount, _ + 1) { i =>
      val (geoTiff, value, last) = (list(i), dataOffsets(i), i + 1 == ifdCount)
      val isBigTiff = geoTiff.options.tiffType == BigTiff
      val offsetSize = if (isBigTiff) 8 else 4
      val (fieldValues, offsetFieldValueBuilder) = value._1
      val segments = geoTiff.imageData.segmentBytes
      val segmentCount = segments.size

      val (tagFieldByteCount, tagDataByteCount) = value._2

      // Compute the offsetFieldValue
      // Sum smaller overviews + offset of the current IFD
      val imageDataStartOffset: Long =
      dataOffsets.slice(i + 1, dataOffsets.length).foldLeft(index) {
        case (acc: Long, (_, _, (absStartOffset: Long, bytesCount: Long))) =>
          acc + absStartOffset + bytesCount
      } + value._3._1

      val offsetFieldValue = {
        val offsets = Array.ofDim[Long](segmentCount)
        var offset = imageDataStartOffset
        segments.getSegments(0 until segmentCount).foreach { case (i, segment) =>
          offsets(i) = offset
          offset += segment.length
        }
        offsetFieldValueBuilder(offsets)
      }

      // Sort the fields by tag code.
      val sortedTagFieldValues = (offsetFieldValue :: fieldValues.toList).sortBy(_.tag).toArray

      // Write the number of tags
      if (isBigTiff) writeLong(sortedTagFieldValues.length)
      else writeShort(sortedTagFieldValues.length)

      // Write tag fields, sorted by tag code.
      val tagDataStartOffset =
        index +
          offsetSize + // next IFD address
          tagFieldByteCount

      var tagDataOffset = tagDataStartOffset

      cfor(0)(_ < sortedTagFieldValues.length, _ + 1) { i =>
        val TiffTagFieldValue(tag, fieldType, length, value) = sortedTagFieldValues(i)
        writeShort(tag)
        writeShort(fieldType)
        if (isBigTiff) writeLong(length) else writeInt(length.toInt)
        if(value.length > offsetSize) {
          if (isBigTiff) writeLong(tagDataOffset) else writeInt(tagDataOffset.toInt)
          tagDataOffset += value.length
        } else {
          var i = 0
          while(i < value.length) {
            writeByte(value(i))
            i += 1
          }
          while(i < offsetSize) {
            writeByte(0.toByte)
            i += 1
          }
        }
      }

      // Write 0 integer to indicate the end of the last IFD.
      if(last) {
        if (isBigTiff) writeLong(0) else writeInt(0)
      } else {
        if (isBigTiff) writeLong(tagDataOffset) else writeInt(tagDataOffset.toInt)
      }

      assert(index == tagDataStartOffset, s"Writer error: index at $index, should be $tagDataStartOffset")
      assert(tagDataOffset == tagDataStartOffset + tagDataByteCount)

      // write tag data
      cfor(0)(_ < sortedTagFieldValues.length, _ + 1) { i =>
        val TiffTagFieldValue(tag, fieldType, length, value) = sortedTagFieldValues(i)
        if(value.length > offsetSize) {
          writeBytes(value)
        }
      }

      imageData(ifdCount - i - 1) = segments -> segmentCount
    }
    
    // write image data in the reversed order
    // smaller IFDs data offset should go first
    imageData.foreach { case (segments, segmentCount) =>
      segments.getSegments(0 until segmentCount).foreach { case (_, segment) =>
        writeBytes(segment)
      }
    }
  }

  def write(optimizedOrder: Boolean = false): Unit = {
    val sourceIFDs = GeoTiffWriter.ifds(source)
    if (sourceIFDs.exists(ifd => GeoTiffWriter.requiresRecompression(ifd.imageData.decompressor))) {
      val outputOrder = geoTiff.imageData.decompressor.byteOrder
      if (IFDs.exists(_.imageData.decompressor.byteOrder != outputOrder))
        throw new IllegalArgumentException("Cannot write re-encoded TIFF with mixed output byte orders")
    }

    // Write the header that determines the endian
    if (geoTiff.imageData.decompressor.byteOrder == ByteOrder.BIG_ENDIAN) {
      val m = 'M'.toByte
      writeByte(m)
      writeByte(m)
    } else {
      val i = 'I'.toByte
      writeByte(i)
      writeByte(i)
    }

    val tiffType = geoTiff.options.tiffType

    // TIFF header code.
    writeShort(tiffType.code.toShort)

    tiffType match {
      case BigTiff =>
        writeShort(8) // offset size, fixed
        writeShort(0) // reserved, fixed
        writeLong(index + 8)// Write tag start offset (immediately after this 8 byte long)
      case Tiff =>
        writeInt(index.toInt + 4) // Write tag start offset (immediately after this 4 byte integer)
    }

    // Append all IFDs
    if(optimizedOrder) appendCloudOptimized(IFDs)
    else append(IFDs)

    dos.flush()
  }
}

/**
 * This exception may be thrown by [[GeoTiffWriter]] in the case where a combination of color space,
 * color map, and sample depth are not supported by the GeoTiff specification. A specific case is
 * when [[GeoTiffOptions.colorSpace]] is set to [[geotrellis.raster.io.geotiff.tags.codes.ColorSpace.Palette]]
 * and [[GeoTiffOptions.colorMap]] is `None` and/or the raster's [[geotrellis.raster.CellType]] is not an 8-bit
 * or 16-bit integral value.
 */
class IncompatibleGeoTiffOptionsException(msg: String, cause: Throwable) extends RuntimeException(msg, cause) {
  def this(msg: String) = this(msg, null)
}
