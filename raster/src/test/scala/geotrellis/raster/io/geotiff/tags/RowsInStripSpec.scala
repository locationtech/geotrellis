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

package geotrellis.raster.io.geotiff.tags

import geotrellis.raster.io.geotiff.tags.codes.PlanarConfigurations.{BandInterleave, PixelInterleave}
import org.scalatest.funspec.AnyFunSpec
import org.scalatest.matchers.should.Matchers

class RowsInStripSpec extends AnyFunSpec with Matchers {
  // 18 rows in strips of 5: every band's last strip holds the remaining 3 rows.
  private def rowsInStrips(planar: Int, strips: Int): Seq[Long] = {
    val tags = TiffTags(
      basicTags = BasicTags(imageLength = 18, rowsPerStrip = 5, samplesPerPixel = 3, stripByteCounts = Some(Array.fill(strips)(1L))),
      nonBasicTags = NonBasicTags(planarConfiguration = Some(planar))
    )
    (0 until strips).map(tags.rowsInStrip(_).get)
  }

  it("shortens the last strip of every band") {
    rowsInStrips(PixelInterleave, 4) shouldBe Seq(5, 5, 5, 3)
    rowsInStrips(BandInterleave, 12) shouldBe Seq(5, 5, 5, 3, 5, 5, 5, 3, 5, 5, 5, 3)
  }
}
