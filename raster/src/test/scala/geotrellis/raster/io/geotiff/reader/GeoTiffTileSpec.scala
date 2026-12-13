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

package geotrellis.raster.io.geotiff.reader

import geotrellis.raster.*
import geotrellis.raster.io.geotiff.*
import geotrellis.raster.io.geotiff.compression.*
import geotrellis.raster.testkit.*

import org.scalatest.funspec.AnyFunSpec

class GeoTiffTileSpec extends AnyFunSpec with RasterMatchers with TileBuilders with GeoTiffTestUtils {

  describe("Creating a GeoTiff tile from an ArrayTile") {
    it("should work against a small int tile") {
      val t = createTile(Array(1, 2, 1, 1, 2, 1, 2, 2, 3, 2, 3, 3, 4, 3, 4, 4,
                               1, 2, 2, 1, 2, 1, 1, 2, 3, 2, 2, 3, 4, 3, 3, 4,
                               1, 1, 2, 1, 2, 2, 1, 2, 3, 3, 2, 3, 4, 4, 3, 4,

                               4, 1, 4, 4, 3, 1, 3, 3, 2, 1, 2, 2, 1, 2, 1, 1,
                               4, 1, 1, 4, 3, 1, 1, 3, 2, 1, 1, 2, 1, 2, 2, 1,
                               4, 4, 1, 4, 3, 3, 1, 3, 2, 2, 1, 2, 1, 1, 2, 1,

                               2, 1, 2, 2, 3, 1, 3, 3, 4, 2, 4, 4, 1, 2, 1, 1,
                               2, 1, 1, 2, 3, 1, 1, 3, 4, 2, 2, 4, 1, 2, 2, 1,
                               2, 2, 1, 2, 3, 3, 1, 3, 4, 4, 2, 4, 1, 1, 2, 1), 16, 9)

      val gt = t.toGeoTiffTile(GeoTiffOptions(Tiled, NoCompression, interleaveMethod = BandInterleave))

      assertEqual(gt, t)
    }

    it("should work against econic.tif Striped NoCompression") {
      val options = GeoTiffOptions(Striped, NoCompression, interleaveMethod = BandInterleave)
      val expected = SinglebandGeoTiff(s"$baseDataPath/econic.tif").tile
      val actual = expected.toGeoTiffTile(options).toArrayTile()

      assertEqual(expected, actual)
    }

    it("should work against econic.tif Striped with Deflate compression") {
      val options = GeoTiffOptions(Striped, DeflateCompression, interleaveMethod = BandInterleave)

      val expected = SinglebandGeoTiff(s"$baseDataPath/econic.tif").tile
      val actual = expected.toGeoTiffTile(options)

      assertEqual(actual, expected)
    }

    it("should work against econic.tif Tiled with no compression") {
      val options = GeoTiffOptions(Tiled, NoCompression, interleaveMethod = BandInterleave)

      val expected = SinglebandGeoTiff(s"$baseDataPath/econic.tif").tile
      val actual = expected.toGeoTiffTile(options)

      assertEqual(actual, expected)
    }

    it("should work against econic.tif Tiled with Deflate compression") {
      val options = GeoTiffOptions(Tiled, Deflate, interleaveMethod = BandInterleave)

      val expected = SinglebandGeoTiff(s"$baseDataPath/econic.tif").tile
      val actual = expected.toGeoTiffTile(options)

      assertEqual(actual, expected)
    }
  }

  describe("GeoTiffTile") {
    it("should preserve raw floating point values with user-defined NoData when copied or cropped") {
      val raw = Array(-9999f, Float.NaN, 1f, 2f, Float.NaN, -9999f)
      val bytes = FloatArrayTile(raw, 3, 2, FloatCellType).toBytes()
      val layout = GeoTiffSegmentLayout(3, 2, Striped(), BandInterleave, Float32BandType)
      val tile = GeoTiffTile(
        new ArraySegmentBytes(Array(bytes)),
        NoCompressor,
        layout,
        NoCompression,
        FloatUserDefinedNoDataCellType(-9999f)
      )

      java.util.Arrays.equals(
        tile.mutable.interpretAs(FloatCellType).toBytes(),
        FloatArrayTile(raw, 3, 2, FloatCellType).toBytes()
      ) shouldBe true

      java.util.Arrays.equals(
        tile.crop(GridBounds(1, 0, 2, 1)).interpretAs(FloatCellType).toBytes(),
        FloatArrayTile(Array(Float.NaN, 1f, Float.NaN, -9999f), 2, 2, FloatCellType).toBytes()
      ) shouldBe true

      // Cropping past tile edges should fill out-of-bounds pixels with the user-defined NoData value (-9999f)
      java.util.Arrays.equals(
        tile.crop(GridBounds(1, 0, 3, 2)).interpretAs(FloatCellType).toBytes(),
        FloatArrayTile(
          Array(
            Float.NaN, 1f,     -9999f,
            Float.NaN, -9999f, -9999f,
            -9999f,    -9999f, -9999f
          ),
          3,
          3,
          FloatCellType
        ).toBytes()
      ) shouldBe true
    }

    it("should fill out-of-bounds pixels with NaN when cropping constant NoData float GeoTiffTile past edges") {
      val raw = Array(1f, 2f, 3f, 4f, Float.NaN, 6f)
      val bytes = FloatArrayTile(raw, 3, 2, FloatCellType).toBytes()
      val layout = GeoTiffSegmentLayout(3, 2, Striped(), BandInterleave, Float32BandType)
      val tile = GeoTiffTile(
        new ArraySegmentBytes(Array(bytes)),
        NoCompressor,
        layout,
        NoCompression,
        FloatConstantNoDataCellType
      )

      java.util.Arrays.equals(
        tile.crop(GridBounds(1, 0, 3, 2)).interpretAs(FloatCellType).toBytes(),
        FloatArrayTile(
          Array(
            2f,        3f, Float.NaN,
            Float.NaN, 6f, Float.NaN,
            Float.NaN, Float.NaN, Float.NaN
          ),
          3,
          3,
          FloatCellType
        ).toBytes()
      ) shouldBe true
    }

    it("should preserve raw floating point values in multiband crops with user-defined NoData") {
      val raw = Array(-9999f, Float.NaN, 1f, 2f, Float.NaN, -9999f)
      val bytes = FloatArrayTile(raw, 3, 2, FloatCellType).toBytes()
      val layout = GeoTiffSegmentLayout(3, 2, Striped(), BandInterleave, Float32BandType)
      val tile = GeoTiffMultibandTile(
        new ArraySegmentBytes(Array(bytes, bytes)),
        NoCompressor,
        layout,
        NoCompression,
        2,
        FloatUserDefinedNoDataCellType(-9999f)
      )
      val result = tile.toArrayTile()

      (0 until result.bandCount).foreach { band =>
        java.util.Arrays.equals(
          result.band(band).interpretAs(FloatCellType).toBytes(),
          FloatArrayTile(raw, 3, 2, FloatCellType).toBytes()
        ) shouldBe true
      }

      val cropped = tile.crop(GridBounds(1, 0, 3, 2))
      (0 until cropped.bandCount).foreach { band =>
        java.util.Arrays.equals(
          cropped.band(band).interpretAs(FloatCellType).toBytes(),
          FloatArrayTile(
            Array(
              Float.NaN, 1f,     -9999f,
              Float.NaN, -9999f, -9999f,
              -9999f,    -9999f, -9999f
            ),
            3,
            3,
            FloatCellType
          ).toBytes()
        ) shouldBe true
      }
    }

    it("should convert from IntConstantNoDataCellType to DoubleConstantNoDataCellType") {
      val arrInt =
        Array(1, 2, 1, 1, 2,
              1, 2, 2, 1, 2,
              1, 1, 2, 1, 2)

      val arrDouble =
        arrInt.map(_.toDouble)

      val t = createTile(arrInt, 5, 3)

      val actual = t.toGeoTiffTile().convert(DoubleConstantNoDataCellType)
      val expected = createTile(arrDouble, 5, 3)

      assertEqual(actual, expected)
    }
  }

  describe("GeoTiffTile cellType combine") {
    it("should union cellTypes") {
      val int = IntArrayTile(Array.ofDim[Int](2).fill(0), 1, 1).toGeoTiffTile()
      val dt = DoubleArrayTile(Array.ofDim[Double](2).fill(0), 1, 1).toGeoTiffTile()

      int.combine(dt)(_ + _).cellType shouldBe int.cellType.union(dt.cellType)
    }
  }
}
