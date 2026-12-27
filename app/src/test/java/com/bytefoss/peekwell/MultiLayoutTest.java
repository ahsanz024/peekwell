package com.bytefoss.peekwell;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** How several cameras share the screen in All cameras. */
public class MultiLayoutTest {
    @Test
    public void twoCamerasSitSideBySideOnA1080pScreen() {
        assertEquals(2, MultiLayout.columns(2, 1920f, 1080f, 0f));
        assertEquals(960f, MultiLayout.tileWidth(2, 1, 1920f, 1080f, 0f), 0.01f);
    }

    @Test
    public void twoCamerasStackOnAnUprightPhone() {
        assertEquals(1, MultiLayout.columns(2, 1080f, 2340f, 0f));
    }

    @Test
    public void threeOrFourCamerasMakeTwoByTwo() {
        assertEquals(2, MultiLayout.columns(3, 1920f, 1080f, 0f));
        assertEquals(2, MultiLayout.columns(4, 1920f, 1080f, 0f));
        assertEquals(960f, MultiLayout.tileWidth(2, 2, 1920f, 1080f, 0f), 0.01f);
    }

    @Test
    public void theGapComesOutOfThePictures() {
        assertEquals(957f, MultiLayout.tileWidth(2, 1, 1920f, 1080f, 6f), 0.01f);
    }

    @Test
    public void oneCameraFillsTheScreen() {
        assertEquals(1, MultiLayout.columns(1, 1920f, 1080f, 0f));
        assertEquals(1920f, MultiLayout.tileWidth(1, 1, 1920f, 1080f, 0f), 0.01f);
    }
}
