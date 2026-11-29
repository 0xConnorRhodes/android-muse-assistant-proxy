package com.connor.musevoice

import org.junit.Assert.assertEquals
import org.junit.Test

class AnnotationMathTest {
    @Test fun fitRectLetterboxesWideImage() {
        val r = AnnotationMath.fitRect(1000f, 1000f, 2000, 1000)
        assertEquals(0f, r.left, 0.01f); assertEquals(250f, r.top, 0.01f)
        assertEquals(1000f, r.width, 0.01f); assertEquals(500f, r.height, 0.01f)
    }
    @Test fun fitRectUnfoldedNearSquare() {
        // Unfolded container, tall screenshot: height limits, centered horizontally.
        val r = AnnotationMath.fitRect(2076f, 2152f, 1080, 2340)
        assertEquals(2152f, r.height, 1f)
        assertEquals(1080f / 2340f * 2152f, r.width, 1f)
        assertEquals((2076f - r.width) / 2f, r.left, 0.01f); assertEquals(0f, r.top, 0.01f)
    }
    @Test fun viewToImageMapsCornersAndCenter() {
        assertEquals(0f to 0f, AnnotationMath.viewToImage(0f, 0f, 500f, 250f, 2000, 1000))
        val c = AnnotationMath.viewToImage(250f, 125f, 500f, 250f, 2000, 1000)
        assertEquals(1000f, c.first, 0.01f); assertEquals(500f, c.second, 0.01f)
        val br = AnnotationMath.viewToImage(500f, 250f, 500f, 250f, 2000, 1000)
        assertEquals(2000f, br.first, 0.01f); assertEquals(1000f, br.second, 0.01f)
    }
    @Test fun penWidthScalesToImage() {
        assertEquals(ANNOTATION_PEN_WIDTH_PX * 4, AnnotationMath.penWidthOnImage(500f, 2000), 0.01f)
    }
    @Test fun fitRectDegenerateIsEmpty() {
        val r = AnnotationMath.fitRect(0f, 100f, 100, 100)
        assertEquals(0f, r.width, 0.01f)
    }
}
