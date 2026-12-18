package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class NativeSeekCandidateTest {
    @Test fun candidateRunsBeforeMutationAndUsesLatestTarget() {
        val batch=ControlSeekBatch()
        val prior=mutableListOf<Long?>()
        val commands=mutableListOf<Pair<Int,NativeSeekResult>>()
        var nativeTarget:Long?=null
        batch.setAuthority({ op, arg ->
            prior.add(batch.targetMs)
            val result=when(op){
                1->{val effect=if(nativeTarget==null)1 else 2;nativeTarget=arg.coerceAtLeast(0);NativeSeekResult(effect,-1,nativeTarget!!)}
                2->{val returned=nativeTarget?:-1;nativeTarget=null;NativeSeekResult(3,returned,-1)}
                else->{nativeTarget=null;NativeSeekResult(4,-1,-1)}
            }
            commands.add(op to result)
            result
        })
        assertTrue(batch.offer(-20L))
        assertFalse(batch.offer(Long.MAX_VALUE))
        assertEquals(Long.MAX_VALUE,batch.take())
        assertNull(batch.take())
        batch.offer(7L)
        batch.clear()
        assertNull(batch.targetMs)
        assertEquals(listOf(null,0L,Long.MAX_VALUE,null,null,7L),prior)
        assertEquals(listOf(
            1 to NativeSeekResult(1,-1L,0L),
            1 to NativeSeekResult(2,-1L,Long.MAX_VALUE),
            2 to NativeSeekResult(3,Long.MAX_VALUE,-1L),
            2 to NativeSeekResult(3,-1L,-1L),
            1 to NativeSeekResult(1,-1L,7L),
            3 to NativeSeekResult(4,-1L,-1L),
        ),commands)
    }

    @Test fun wrongEffectOrTargetDisablesCandidateAndPreservesKotlinBehavior() {
        for(wrong in listOf(NativeSeekResult(2,-1L,12L),NativeSeekResult(1,12L,12L),NativeSeekResult(1,-1L,13L))) {
            val batch=ControlSeekBatch()
            var calls=0
            batch.setAuthority({ _, _ -> calls++;wrong })
            assertTrue(batch.offer(12L))
            assertFalse(batch.offer(13L))
            assertEquals(13L,batch.take())
            assertEquals(1,calls)
        }
    }

    @Test fun unavailableOrThrowingCandidateFallsBackOnceAndDoesNotRecur() {
        val candidates=listOf<(Int,Long)->NativeSeekResult?>(
            { _,_->null }, { _,_->throw IllegalStateException("unavailable") },
            { _,_->throw UnsatisfiedLinkError("unavailable") },
        )
        for(candidate in candidates) {
            val batch=ControlSeekBatch()
            var calls=0
            batch.setAuthority({ op,arg->calls++;candidate(op,arg) })
            assertTrue(batch.offer(12L))
            assertFalse(batch.offer(13L))
            assertEquals(13L,batch.take())
            assertNull(batch.take())
            assertEquals(1,calls)
        }
    }

    @Test fun switchingModesRequiresIdleAndDisablingClearsEitherMode() {
        val batch=ControlSeekBatch()
        var observed=0
        var candidateCalls=0
        batch.setObserver { _,_,_,pending,_->
            observed++
            assertEquals(batch.targetMs?:-1L,pending)
        }
        batch.offer(1L)
        assertThrows(IllegalStateException::class.java){ batch.setAuthority({ _,_->null }) }
        batch.take()
        batch.setAuthority({ _,arg->candidateCalls++;NativeSeekResult(1,-1,arg) })
        batch.offer(2L)
        assertThrows(IllegalStateException::class.java){batch.setObserver { _,_,_,_,_-> }}
        batch.setObserver(null)
        batch.take()
        assertEquals(1,candidateCalls)
        assertEquals(2,observed)
        batch.setObserver { _,_,_,_,_->observed++ }
        batch.setAuthority(null)
        batch.offer(3L)
        assertEquals(3L,batch.take())
        assertEquals(2,observed)
    }

    @Test fun replacementDuringReplyOrRejectionCannotReplayIntoNewOwner() {
        for(reject in listOf(false,true)) {
            val batch=ControlSeekBatch()
            var target=-1L
            fun replace() {
                batch.setAuthority({ op,arg ->
                    if(op==1){target=arg;NativeSeekResult(1,-1,arg)}
                    else NativeSeekResult(3,target,-1)
                })
                assertTrue(batch.offer(900))
            }
            batch.setAuthority({ _,arg ->
                if(reject)null else { replace();NativeSeekResult(1,-1,arg) }
            },::replace)
            assertFalse(batch.offer(100))
            assertEquals(900L,batch.targetMs)
            assertEquals(900L,batch.take())
            assertEquals(0L,batch.referenceDecisions)
        }
    }

    @Test fun sameCallbackReinstalledDuringDispatchCannotResurrectOldTarget() {
        val batch=ControlSeekBatch()
        lateinit var callback:(Int,Long)->NativeSeekResult?
        callback={_,arg->batch.setAuthority(callback);NativeSeekResult(1,-1,arg)}
        batch.setAuthority(callback)
        assertFalse(batch.offer(31))
        assertNull(batch.targetMs)
        assertEquals(0L,batch.referenceDecisions)
    }

    @Test fun candidateCanDisableItselfBeforeReturningWithoutLosingFinalSeek() {
        val batch=ControlSeekBatch()
        var calls=0
        batch.setAuthority({ _,arg->calls++;batch.setAuthority(null);NativeSeekResult(1,-1,arg) })
        assertTrue(batch.offer(1L))
        assertFalse(batch.offer(2L))
        assertEquals(2L,batch.take())
        assertEquals(1,calls)
    }
    @Test fun authoritySkipsReferenceAndRejectsWrongPlatformReceipt(){
        val batch=ControlSeekBatch()
        var nativeTarget:Long?=null
        var rejected=0
        batch.setAuthority({op,arg->when(op){
            1->{val effect=if(nativeTarget==null)1 else 2;nativeTarget=arg.coerceAtLeast(0);NativeSeekResult(effect,-1,nativeTarget!!)}
            2->{val returned=nativeTarget?:-1;nativeTarget=null;NativeSeekResult(3,returned,-1)}
            else->{nativeTarget=null;NativeSeekResult(4,-1,-1)}
        }},{rejected++})
        assertTrue(batch.offer(-5));assertFalse(batch.offer(12));assertEquals(12L,batch.take())
        assertNull(batch.take());batch.clear()
        assertEquals(0L,batch.referenceDecisions);assertEquals(0,rejected)
        batch.setAuthority({_,_->NativeSeekResult(2,-1,44)},{rejected++})
        assertTrue(batch.offer(44));assertFalse(batch.offer(55));assertEquals(55L,batch.take())
        assertEquals(3L,batch.referenceDecisions);assertEquals(1,rejected)
    }
}
