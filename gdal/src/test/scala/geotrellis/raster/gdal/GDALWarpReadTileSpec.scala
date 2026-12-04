/*
 * Copyright 2019 Azavea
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

package geotrellis.raster.gdal

import geotrellis.proj4.*
import geotrellis.raster.*
import geotrellis.raster.testkit.*
import geotrellis.raster.io.geotiff.*
import geotrellis.raster.io.geotiff.reader.GeoTiffReader
import geotrellis.vector.Extent

import org.scalatest.funspec.AnyFunSpec

class GDALWarpReadTileSpec extends AnyFunSpec with RasterMatchers {
  val path = Resource.path("vlm/slope.tif")

  describe("reading a GeoTiff") {
    it("should read full raster correct") {
      val filePath = Resource.path("vlm/aspect-tiled.tif")
      val dataset = GDALDataset(filePath)
      val gdalTile = dataset.readMultibandTile()
      val gtTile = GeoTiffReader.readMultiband(filePath).tile.toArrayTile()

      gdalTile.cellType shouldBe gtTile.cellType
      assertEqual(gdalTile, gtTile)
    }

    it("should read a raster with bad nodata value set correct") {
      val filePath = Resource.path("vlm/badnodata.tif")
      // using a small extent to make tests work faster
      val ext = Extent(680138.59203, 4904905.667, 680189.7, 4904955.9)
      val dataset = GDALDataset(filePath)
      val gdalTile = dataset.readMultibandTile(dataset.rasterExtent.gridBoundsFor(ext, clamp = false))
      val gtTile = GeoTiffReader.readMultiband(filePath, ext).tile.toArrayTile()

      gdalTile.cellType shouldBe gtTile.cellType
      assertEqual(gdalTile, gtTile)
    }

    // https://github.com/locationtech/geotrellis/issues/3377
    // 4x2 rasters: [0, 1, 1000, 131071] (17 bits) or [0, 1000, 16777217, 4294967294] (32 bits).
    Seq(
      "uint32-nbits17"         -> Seq(0.0, 1.0, 1000.0, 131071.0),
      "uint32-nbits17-nodata0" -> Seq(0.0, 1.0, 1000.0, 131071.0),
      "uint32-nbits32"         -> Seq(0.0, 1000.0, 16777216.0, 4294967296.0),
      "uint32-nbits32-nodata0" -> Seq(0.0, 1000.0, 16777216.0, 4294967296.0)
    ).foreach { case (filename, row) =>
      it(s"should read UInt32 raster $filename correct") {
        val filePath = Resource.path(s"vlm/$filename.tif")
        val gdalTile = GDALDataset(filePath).readMultibandTile()
        val gtTile = GeoTiffReader.readMultiband(filePath).tile.toArrayTile()
        val band = gdalTile.band(0)

        band.cellType shouldBe a[FloatCells]
        (for (r <- 0 until band.rows; c <- 0 until band.cols) yield band.getDouble(c, r)) shouldBe (row ++ row.reverse)
        gdalTile.cellType shouldBe gtTile.cellType
        assertEqual(gdalTile, gtTile)
      }
    }

    Seq(
      "float16-deflate-predictor3-pixel-tiled",
      "float16-lzw-predictor2-band-striped-be"
    ).foreach { filename =>
      it(s"should read Float16 raster $filename widened to Float32") {
        val filePath = Resource.path(s"vlm/$filename.tif")
        val dataset = GDALDataset(filePath)
        val gdalTile = dataset.readMultibandTile()
        val gtTile = GeoTiffReader.readMultiband(filePath).tile
        val original = GeoTiffReader.readMultiband(Resource.path("vlm/float16-original-float32.tif")).tile

        GDALDataType.intToGDALDataType(dataset.dataType(GDALDataset.SOURCE)) shouldBe TypeFloat16
        gdalTile.cellType shouldBe FloatUserDefinedNoDataCellType(-1000f)
        gdalTile.cellType shouldBe gtTile.cellType
        assertEqual(gdalTile, original)
        assertEqual(gdalTile, gtTile)
      }
    }

    it("should match one read with GeoTools") {
      println("Reading with GDAL...")
      val dataset = GDALDataset(path)
      val raster = dataset.readMultibandRaster()
      val gdRaster = raster.tile.band(0)
      val gdExt = raster.extent
      println("Reading with GeoTools....")
      val Raster(gtRaster, gtExt) = SinglebandGeoTiff(path).raster
      println("Done.")

      gdExt.xmin should be(gtExt.xmin +- 0.00001)
      gdExt.xmax should be(gtExt.xmax +- 0.00001)
      gdExt.ymin should be(gtExt.ymin +- 0.00001)
      gdExt.ymax should be(gtExt.ymax +- 0.00001)

      gdRaster.cols should be(gtRaster.cols)
      gdRaster.rows should be(gtRaster.rows)

      gdRaster.cellType.toString.take(7) should be(gtRaster.cellType.toString.take(7))

      println("Comparing rasters...")
      for (col <- 0 until gdRaster.cols) {
        for (row <- 0 until gdRaster.rows) {
          val actual = gdRaster.getDouble(col, row)
          val expected = gtRaster.getDouble(col, row)
          withClue(s"At ($col, $row): GDAL - $actual  GeoTools - $expected") {
            isNoData(actual) should be(isNoData(expected))
            if (isData(actual)) actual should be(expected)
          }
        }
      }
    }

    it("should do window reads") {
      val dataset = GDALDataset(path)
      val gtiff = MultibandGeoTiff(path)
      val gridBounds = GridBounds(dataset.dimensions).split(15, 21)

      gridBounds.foreach { gb =>
        val actualTile = dataset.readMultibandTile(gb)
        val expectedTile = gtiff.tile.crop(gb)

        assertEqual(actualTile, expectedTile)
      }
    }

    it("should read CRS from file") {
      val dataset = GDALDataset(Resource.path("vlm/all-ones.tif"), Array())
      dataset.crs.epsgCode should equal(LatLng.epsgCode)
    }
  }

  describe("reading a JPEG2000") {
    val lengthExpected = 100
    type TypeExpected = UShortCells
    val jpeg2000Path = Resource.path("vlm/jpeg2000-test-files/testJpeg2000.jp2")
    val jpegTiffPath = Resource.path("vlm/jpeg2000-test-files/jpegTiff.tif")

    val jpegDataset = GDALDataset(jpeg2000Path)
    val tiffDataset = GDALDataset(jpegTiffPath)

    val gridBounds: Iterator[GridBounds[Int]] =
      GridBounds(jpegDataset.dimensions).split(20, 15)

    it("should read a JPEG2000 from a file") {
      val raster = Raster(jpegDataset.readMultibandTile(), jpegDataset.rasterExtent.extent)
      val tile = raster.tile
      val extent = raster.rasterExtent

      extent.cols should be(lengthExpected)
      extent.rows should be(lengthExpected)
      tile.cellType shouldBe a[TypeExpected]
    }

    it("should do window reads") {
      gridBounds.foreach { gb =>
        val actualTile = jpegDataset.readMultibandTile(gb)
        val expectedTile = tiffDataset.readMultibandTile(gb)

        assertEqual(actualTile, expectedTile)
      }
    }
  }
}