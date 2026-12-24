package com.aidexx.reader

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeaderLayoutPolicyTest {
    @Test fun dashboardFitsTypicalPhone() {
        assertTrue(HeaderLayoutPolicy.useSingleRow(336f, 1f, false, true))
    }

    @Test fun secondaryScreenFitsTypicalPhoneWithHomeIcon() {
        assertTrue(HeaderLayoutPolicy.useSingleRow(336f, 1f, true, true))
    }

    @Test fun narrowScreenStacksInsteadOfClippingActions() {
        assertFalse(HeaderLayoutPolicy.useSingleRow(296f, 1f, true, true))
        assertFalse(HeaderLayoutPolicy.useSingleRow(296f, 1f, false, true))
    }

    @Test fun enlargedTextStacks() {
        assertFalse(HeaderLayoutPolicy.useSingleRow(336f, 1.5f, true, true))
        assertFalse(HeaderLayoutPolicy.useSingleRow(336f, 1.5f, false, true))
    }

    @Test fun widerScreenAndUnpairedScreenKeepSingleRow() {
        assertTrue(HeaderLayoutPolicy.useSingleRow(600f, 1.5f, true, true))
        assertTrue(HeaderLayoutPolicy.useSingleRow(296f, 1f, true, false))
    }
}
