package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class MediaRequestRoleTest {
    @Test fun roleIsScopedToOpenAndRestoredAfterNestedFailure() {
        assertEquals(PlanVRequestRole.UNCLASSIFIED, MediaRequestRole.current())
        MediaRequestRole.withRole(PlanVRequestRole.MANDATORY) {
            assertEquals(PlanVRequestRole.MANDATORY, MediaRequestRole.current())
            assertThrows(IllegalStateException::class.java) {
                MediaRequestRole.withRole(PlanVRequestRole.SPECULATIVE) {
                    assertEquals(PlanVRequestRole.SPECULATIVE, MediaRequestRole.current())
                    throw IllegalStateException()
                }
            }
            assertEquals(PlanVRequestRole.MANDATORY, MediaRequestRole.current())
        }
        assertEquals(PlanVRequestRole.UNCLASSIFIED, MediaRequestRole.current())
    }
    @Test fun receiptIsBoundToExactScopedOpenAndDoesNotLeak() {
        val receipt = OptionalGroupReceipt()
        MediaRequestRole.withRole(PlanVRequestRole.SPECULATIVE, receipt) {
            assertSame(receipt, MediaRequestRole.receipt())
            MediaRequestRole.withRole(PlanVRequestRole.MANDATORY) { assertNull(MediaRequestRole.receipt()) }
            assertSame(receipt, MediaRequestRole.receipt())
        }
        assertNull(MediaRequestRole.receipt())
    }

    @Test fun opaqueRequestIdentityNeverEscapesItsNestedOpen() {
        assertNull(MediaRequestRole.requestId())
        MediaRequestRole.withRole(PlanVRequestRole.MANDATORY,requestId=42L){
            assertEquals(42L,MediaRequestRole.requestId()!!)
            MediaRequestRole.withRole(PlanVRequestRole.SPECULATIVE,requestId=43L){
                assertEquals(43L,MediaRequestRole.requestId()!!)
            }
            assertEquals(42L,MediaRequestRole.requestId()!!)
        }
        assertNull(MediaRequestRole.requestId())
    }

}
