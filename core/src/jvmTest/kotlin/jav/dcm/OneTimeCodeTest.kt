package jav.dcm

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class OneTimeCodeTest {
    @Test fun codes() {
        assertEquals("482913", OneTimeCode.find("Your verification code is 482913. Don't share it."))
        assertEquals("482913", OneTimeCode.find("Your code: 482 913"))
        assertEquals("123456", OneTimeCode.find("G-123456 is your Google verification code."))
        assertEquals("4821", OneTimeCode.find("Codul tau este 4821"))
        assertEquals("73019", OneTimeCode.find("73019 is your login code for Example"))
        assertEquals("A7K29Q", OneTimeCode.find("Use code A7K29Q to sign in"))
        assertEquals("889012", OneTimeCode.find("Microsoft account: 889012"))
    }

    @Test fun notCodes() {
        assertNull(OneTimeCode.find("Happy new year 2027!"))
        assertNull(OneTimeCode.find("Your bill of 1500 RON is due on 15.01"))
        assertNull(OneTimeCode.find("Call me at +40 722 123 456"))
        assertNull(OneTimeCode.find("See you at 18:30"))
    }
}
