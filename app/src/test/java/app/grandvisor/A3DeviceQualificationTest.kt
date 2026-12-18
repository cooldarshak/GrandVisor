package app.grandvisor

import org.junit.Assert.assertEquals
import org.junit.Test

class A3DeviceQualificationTest {
    @Test fun exactTclIdentityNeverExtrapolatesToAnotherApiOrModel(){
        assertEquals("TCL_G09_API31_TV",A3DeviceQualification.family(true,"TCL","G09",31))
        assertEquals("OTHER_TV",A3DeviceQualification.family(true,"TCL","G09",32))
        assertEquals("OTHER_TV",A3DeviceQualification.family(true,"TCL","G10",31))
        assertEquals("OTHER_PHONE",A3DeviceQualification.family(false,"TCL","G09",31))
        assertEquals("SAMSUNG_PHONE_FAMILY",A3DeviceQualification.family(false,"samsung","unknown",37))
        assertEquals("OTHER_TV",A3DeviceQualification.family(true,"Samsung","unknown",31))
    }
}
