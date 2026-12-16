package com.helios.mobile.presentation.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeliosScreenScrollTest {

    @Test
    fun `empty list or non-scrollable list counts as following bottom`() {
        assertTrue(
            isViewportNearBottom(
                ScrollViewportSnapshot(
                    canScrollForward = false,
                    totalItemsCount = 4,
                    lastVisibleIndex = 3,
                    lastVisibleBottomOffset = 900,
                    viewportEndOffset = 1000,
                )
            )
        )
    }

    @Test
    fun `bottom anchor or tail item slightly below viewport within threshold stays near bottom`() {
        assertTrue(
            isViewportNearBottom(
                ScrollViewportSnapshot(
                    canScrollForward = true,
                    totalItemsCount = 6,
                    lastVisibleIndex = 5,
                    lastVisibleBottomOffset = 1080,
                    viewportEndOffset = 1000,
                )
            )
        )
        assertTrue(
            isViewportNearBottom(
                ScrollViewportSnapshot(
                    canScrollForward = true,
                    totalItemsCount = 6,
                    lastVisibleIndex = 4,
                    lastVisibleBottomOffset = 1050,
                    viewportEndOffset = 1000,
                )
            )
        )
    }

    @Test
    fun `scrolled upward into history pauses auto scroll cleanly`() {
        assertFalse(
            isViewportNearBottom(
                ScrollViewportSnapshot(
                    canScrollForward = true,
                    totalItemsCount = 12,
                    lastVisibleIndex = 7,
                    lastVisibleBottomOffset = 950,
                    viewportEndOffset = 1000,
                )
            )
        )
        assertFalse(
            isViewportNearBottom(
                ScrollViewportSnapshot(
                    canScrollForward = true,
                    totalItemsCount = 12,
                    lastVisibleIndex = 11,
                    lastVisibleBottomOffset = 1400,
                    viewportEndOffset = 1000,
                )
            )
        )
    }
}
